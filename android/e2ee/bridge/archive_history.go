package bridge

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"sort"
	"strconv"
	"time"

	"go.mau.fi/mautrix-meta/pkg/messagix/securehistory"
	messagixTypes "go.mau.fi/mautrix-meta/pkg/messagix/types"
	"go.mau.fi/whatsmeow"
	"go.mau.fi/whatsmeow/proto/waMsgApplication"
	"go.mau.fi/whatsmeow/types"
	"google.golang.org/protobuf/proto"
)

// DecodeArchiveMessage converts one decrypted Labyrinth archive message into
// the same E2EEMessage shape used by the live Messenger E2EE event bridge.
func (c *Client) DecodeArchiveMessage(archived *securehistory.DecryptedMessage, threadID string, isGroup bool) (*E2EEMessage, error) {
	if archived == nil || archived.Message == nil || archived.Message.Message == nil {
		return nil, errors.New("missing decrypted Messenger archive message")
	}
	backupMessage := archived.Message.Message
	transport := backupMessage.GetEncryptedTransportMessage()
	if len(transport) == 0 {
		return nil, nil
	}
	var application waMsgApplication.MessageApplication
	if err := proto.Unmarshal(transport, &application); err != nil {
		return nil, fmt.Errorf("invalid archived Messenger application: %w", err)
	}
	decoded, err := whatsmeow.DecodeFBApplication(&application)
	if err != nil {
		return nil, fmt.Errorf("decode archived Messenger application: %w", err)
	}
	metadata := backupMessage.GetMetadata()
	if metadata == nil || metadata.GetMessageID() == "" || metadata.GetSenderID() == "" {
		return nil, errors.New("missing Messenger archive message metadata")
	}
	senderID, err := strconv.ParseInt(metadata.GetSenderID(), 10, 64)
	if err != nil || senderID <= 0 {
		return nil, errors.New("invalid Messenger archive sender ID")
	}
	threadKey, err := strconv.ParseInt(threadID, 10, 64)
	if err != nil || threadKey <= 0 {
		return nil, errors.New("invalid Messenger archive thread ID")
	}
	server := types.MessengerServer
	if isGroup {
		server = types.GroupServer
	}
	chat := types.NewJID(threadID, server)
	decoded.Info = types.MessageInfo{
		MessageSource: types.MessageSource{
			Chat:     chat,
			Sender:   types.NewJID(metadata.GetSenderID(), types.MessengerServer),
			IsFromMe: senderID == c.FBID,
			IsGroup:  isGroup,
		},
		ID:        metadata.GetMessageID(),
		Timestamp: time.UnixMilli(archived.Message.TimestampMS),
	}
	message := c.extractE2EEMessage(&decoded, senderID)
	if message == nil {
		return nil, nil
	}
	message.ID = metadata.GetMessageID()
	message.ThreadID = threadKey
	message.ChatJID = chat.String()
	for index, attachment := range archived.Attachments {
		if attachment.URL == "" {
			continue
		}
		if index < len(message.Attachments) {
			message.Attachments[index].URL = attachment.URL
		} else {
			message.Attachments = append(message.Attachments, &Attachment{Type: "file", URL: attachment.URL})
		}
	}
	return message, nil
}


// buildArchiveRangePayload keeps Messenger's visible thread JID separate from
// the local-sync server thread key. Hybrid E2EE threads can have different IDs.
func buildArchiveRangePayload(device *securehistory.Device, threadJID, serverThreadKey string, before bool, timestampMS int64, count int) ([]byte, error) {
	if device == nil || device.ID == "" || device.BackupID == "" || len(device.MailboxRootKey) == 0 || len(device.OCMFClientState) == 0 {
		return nil, errors.New("archive device is not enrolled")
	}
	jidKey, err := strconv.ParseInt(threadJID, 10, 64)
	if err != nil || jidKey <= 0 { return nil, errors.New("invalid Messenger archive thread JID") }
	serverKey, err := strconv.ParseInt(serverThreadKey, 10, 64)
	if err != nil || serverKey <= 0 || timestampMS < 0 || timestampMS > 1<<48-1 || count <= 0 {
		return nil, errors.New("invalid Messenger archive range")
	}
	epochs := make([]string, 0, len(device.Epochs))
	for id := range device.Epochs { epochs = append(epochs, id) }
	sort.Strings(epochs)
	direction := 2
	if before { direction = 1 }
	return json.Marshal(map[string]any{
		"restore_context": map[string]any{"act_thread_id": threadJID, "site": "www", "source": -1, "tam_thread_subtype": 0},
		"success": map[string]any{
			"device_context": map[string]any{
				"device_id": device.ID, "locally_available_epochs": epochs,
				"raw_tokens": map[string]any{"mailbox_root_key": device.MailboxRootKey, "ocmf_client_state_blob": device.OCMFClientState},
			},
			"direction": direction, "query_num_messages": count,
			"reference_timestamp": strconv.FormatInt(timestampMS, 10),
			"server_thread_key": serverKey, "source": -1,
		},
	})
}

// fetchArchiveMessages mirrors mautrix-meta's Secure Storage range request,
// adding the distinct server thread key required by hybrid Messenger threads.
func FetchArchiveMessages(ctx context.Context, history *securehistory.Client, device *securehistory.Device, threadJID, serverThreadKey string, before bool, timestampMS int64, count int) (*securehistory.MessageRange, error) {
	if history == nil || history.HTTP == nil || history.AppID == "" { return nil, errors.New("Messenger Secure Storage is unavailable") }
	payload, err := buildArchiveRangePayload(device, threadJID, serverThreadKey, before, timestampMS, count)
	if err != nil { return nil, err }
	response, body, err := history.HTTP.MakeGraphQLRequest(ctx, "EBMessageRangeQueryForThreadsQuery", map[string]any{
		"app_id": history.AppID, "includeAttachmentData": true,
		"restore_payload_strings": []string{string(payload)}, "restore_type": "RANGE_QUERY_RESTORE",
	})
	if err != nil { return nil, fmt.Errorf("Messenger archive range request failed: %w", err) }
	if response == nil || response.StatusCode != http.StatusOK {
		if response == nil { return nil, errors.New("Messenger archive range request returned no HTTP response") }
		return nil, fmt.Errorf("Messenger archive range request returned HTTP %d", response.StatusCode)
	}
	var envelope struct {
		messagixTypes.ErrorResponse
		Data map[string]json.RawMessage `json:"data"`
	}
	if err = json.Unmarshal(body, &envelope); err != nil { return nil, fmt.Errorf("invalid Messenger archive range response: %w", err) }
	if err = envelope.AsError(); err != nil { return nil, fmt.Errorf("Messenger archive range GraphQL error: %w", err) }
	raw, ok := envelope.Data["viewer"]
	if !ok || len(raw) == 0 || string(raw) == "null" { return nil, errors.New("Messenger archive response is missing viewer data") }
	var result struct {
		Backup *struct {
			Mailbox *struct { Ranges []*securehistory.MessageRange `json:"messages_from_selected_threads"` } `json:"mailbox"`
		} `json:"encrypted_backup"`
	}
	if err = json.Unmarshal(raw, &result); err != nil { return nil, fmt.Errorf("invalid Messenger archive range data: %w", err) }
	if result.Backup == nil || result.Backup.Mailbox == nil || len(result.Backup.Mailbox.Ranges) != 1 || result.Backup.Mailbox.Ranges[0] == nil {
		return nil, errors.New("missing Messenger archive range response")
	}
	page := result.Backup.Mailbox.Ranges[0]
	switch {
	case page.DeleteMailbox: return nil, securehistory.ErrArchiveDeleted
	case page.ThreadMissing: return nil, securehistory.ErrArchiveThreadNotFound
	case page.Exception != nil: return nil, fmt.Errorf("%w: %s", securehistory.ErrArchiveRangeRejected, *page.Exception)
	case page.BackupID != "" && page.BackupID != device.BackupID: return nil, securehistory.ErrArchiveBackupMismatch
	case page.Range == nil || page.Range.HasMoreBefore == nil || page.Range.HasMoreAfter == nil: return nil, errors.New("missing Messenger archive pagination")
	}
	return page, nil
}
