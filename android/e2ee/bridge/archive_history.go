package bridge

import (
	"errors"
	"fmt"
	"strconv"
	"time"

	"go.mau.fi/mautrix-meta/pkg/messagix/securehistory"
	"go.mau.fi/whatsmeow"
	"go.mau.fi/whatsmeow/proto/waArmadilloBackupMessage"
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
	payload := backupMessage.GetPayload()
	transport, ok := payload.(*waArmadilloBackupMessage.BackupMessage_EncryptedTransportMessage)
	if !ok {
		return nil, nil
	}
	var application waMsgApplication.MessageApplication
	if err := proto.Unmarshal(transport.EncryptedTransportMessage, &application); err != nil {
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
