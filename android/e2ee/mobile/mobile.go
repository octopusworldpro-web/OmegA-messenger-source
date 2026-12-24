package mobile

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"

	"go.mau.fi/mautrix-meta/pkg/messagix/securehistory"
	"go.mau.fi/whatsmeow/types"

	"github.com/octopusworldpro-web/omega-messenger-e2ee/bridge"
)

type Bridge struct {
	mu             sync.Mutex
	historyMu      sync.Mutex
	client         *bridge.Client
	expectedUserID int64
	historyDevice  *securehistory.Device
}

type historyPage struct {
	Messages       []*bridge.E2EEMessage "json:\"messages\""
	Before         int64                 "json:\"before\""
	After          int64                 "json:\"after\""
	HasMoreBefore  bool                  "json:\"hasMoreBefore\""
	HasMoreAfter   bool                  "json:\"hasMoreAfter\""
	DecodeErrors   int                   "json:\"decodeErrors,omitempty\""
}

func NewBridge() *Bridge { return &Bridge{} }

// Init accepts the existing authenticated cookie header and Android-Keystore
// decrypted device state. It never writes device keys to disk itself.
func (b *Bridge) Init(cookieHeader, expectedUserID, deviceData, historyDeviceData, mediaTempDir string) error {
	b.Close()
	expected, err := strconv.ParseInt(strings.TrimSpace(expectedUserID), 10, 64)
	if err != nil || expected <= 0 {
		return errors.New("a verified Messenger account ID is required")
	}
	if err = validateMessengerCookieHeader(cookieHeader, strconv.FormatInt(expected, 10)); err != nil {
		return err
	}
	cookies := parseCookieHeader(cookieHeader)
	if strings.TrimSpace(deviceData) == "" {
		memoryStore, storeErr := bridge.NewDeviceStoreMemoryOnly()
		if storeErr != nil {
			return fmt.Errorf("create in-memory E2EE identity: %w", storeErr)
		}
		deviceData, err = memoryStore.GetDeviceData()
		if err != nil {
			return fmt.Errorf("serialize in-memory E2EE identity: %w", err)
		}
	}
	client, err := bridge.NewClient(&bridge.ClientConfig{
		Cookies:    cookies,
		Platform:   "facebook",
		DeviceData:   deviceData,
		MediaTempDir: strings.TrimSpace(mediaTempDir),
		LogLevel:     "none",
	})
	if err != nil {
		return fmt.Errorf("initialize Messenger E2EE client: %w", err)
	}
	var restoredDevice *securehistory.Device
	if strings.TrimSpace(historyDeviceData) != "" {
		if err = json.Unmarshal([]byte(historyDeviceData), &restoredDevice); err != nil {
			client.Disconnect()
			return fmt.Errorf("invalid encrypted history-device state: %w", err)
		}
		if restoredDevice == nil || restoredDevice.BackupID == "" || (restoredDevice.ID == "" && restoredDevice.Enrollment == nil) {
			client.Disconnect()
			return errors.New("encrypted history-device state is incomplete")
		}
	}
	b.mu.Lock()
	b.client = client
	b.expectedUserID = expected
	b.mu.Unlock()
	b.historyMu.Lock()
	b.historyDevice = restoredDevice
	b.historyMu.Unlock()
	return nil
}

func parseCookieHeader(header string) map[string]string {
	cookies := make(map[string]string)
	for _, part := range strings.Split(header, ";") {
		name, value, ok := strings.Cut(strings.TrimSpace(part), "=")
		if !ok || name == "" {
			continue
		}
		cookies[name] = value
	}
	return cookies
}

func validateMessengerCookieHeader(header, expectedUserID string) error {
	values := parseCookieHeader(header)
	if strings.TrimSpace(expectedUserID) == "" || values["c_user"] != expectedUserID {
		return errors.New("Messenger session cookies do not match the active app account")
	}
	missing := make([]string, 0, 2)
	for _, name := range []string{"xs", "datr"} {
		if strings.TrimSpace(values[name]) == "" {
			missing = append(missing, name)
		}
	}
	if len(missing) > 0 {
		return fmt.Errorf("Messenger session is missing required Facebook cookie(s): %s; sign in again to refresh the session", strings.Join(missing, ", "))
	}
	return nil
}

func (b *Bridge) snapshot() (*bridge.Client, int64, error) {
	b.mu.Lock()
	defer b.mu.Unlock()
	if b.client == nil {
		return nil, 0, errors.New("Messenger E2EE bridge is not initialized")
	}
	return b.client, b.expectedUserID, nil
}

func (b *Bridge) Connect() (string, error) {
	client, expected, err := b.snapshot()
	if err != nil {
		return "", err
	}
	user, _, err := client.Connect()
	if err != nil {
		return "", err
	}
	if client.FBID != expected {
		client.Disconnect()
		return "", errors.New("authenticated Messenger account does not match the active app account")
	}
	name := ""
	if user != nil {
		name = user.Name
	}

	// Return the first locally available thread snapshot immediately. Older
	// encrypted inbox pages are fetched by SyncInboxThreads in the background,
	// after the realtime transports have started.
	threads := client.GetThreads()
	threadTypeCounts := make(map[string]int)
	encryptedThreadCount := 0
	for _, thread := range threads {
		if thread == nil {
			continue
		}
		key := strconv.Itoa(thread.Type)
		threadTypeCounts[key]++
		if b.IsE2EEThreadType(int64(thread.Type)) {
			encryptedThreadCount++
		}
	}
	return marshal(map[string]any{
		"userId": client.FBID,
		"name": name,
		"threadCacheCount": len(threads),
		"encryptedThreadCount": encryptedThreadCount,
		"threadTypeCounts": threadTypeCounts,
	})
}

// SyncInboxThreads fetches older Messenger local-sync inbox pages. It is
// deliberately separate from Connect so pagination cannot delay E2EE startup.
func (b *Bridge) SyncInboxThreads() (string, error) {
	client, _, err := b.snapshot()
	if err != nil {
		return "", err
	}
	pages, err := client.SyncInboxThreads()
	if err != nil {
		return "", err
	}
	threads := client.GetThreads()
	encrypted := 0
	for _, thread := range threads {
		if thread != nil && b.IsE2EEThreadType(int64(thread.Type)) {
			encrypted++
		}
	}
	return marshal(map[string]any{
		"pages": pages,
		"threadCacheCount": len(threads),
		"encryptedThreadCount": encrypted,
	})
}

func (b *Bridge) ConnectE2EE() error {
	client, _, err := b.snapshot()
	if err != nil {
		return err
	}
	if client.IsE2EEConnected() {
		return nil
	}
	return client.ConnectE2EE()
}

func (b *Bridge) IsE2EEConnected() bool {
	client, _, err := b.snapshot()
	return err == nil && client.IsE2EEConnected()
}

// Messenger's default end-to-end encrypted conversations use Tincan thread
// types 7, 8 and 13. WhatsApp-interoperable encrypted conversations use 15
// and 16. Treating only IsWhatsApp() as encrypted misses normal Messenger E2EE.
func (b *Bridge) IsE2EEThreadType(threadType int64) bool {
	switch threadType {
	case 7, 8, 13, 15, 16:
		return true
	default:
		return false
	}
}

func (b *Bridge) IsGroupThreadType(threadType int64) bool {
	return threadType == 8 || threadType == 16
}

// GetThreadType reads the numeric thread type from the authenticated
// Messenger local-sync cache. Zero means that the thread is not cached yet.
func (b *Bridge) GetThreadType(threadID string) int64 {
	client, _, err := b.snapshot()
	if err != nil {
		return 0
	}
	threadKey, err := strconv.ParseInt(strings.TrimSpace(threadID), 10, 64)
	if err != nil || threadKey <= 0 {
		return 0
	}
	return client.GetThreadType(threadKey)
}

// GetE2EEThreads returns Messenger local-sync conversations whose native
// thread types are end-to-end encrypted. These can be absent from FCA's
// classic GraphQL inbox response, so Android merges them into the inbox.
func (b *Bridge) GetE2EEThreads() (string, error) {
	client, _, err := b.snapshot()
	if err != nil {
		return "", err
	}
	// Thread metadata is available from the authenticated local-sync cache
	// even while the E2EE socket is reconnecting.
	threads := client.GetThreads()
	encrypted := make([]*bridge.Thread, 0, len(threads))
	for _, thread := range threads {
		if thread != nil && b.IsE2EEThreadType(int64(thread.Type)) {
			encrypted = append(encrypted, thread)
		}
	}
	sort.SliceStable(encrypted, func(i, j int) bool {
		return encrypted[i].LastActivityTimestampMs > encrypted[j].LastActivityTimestampMs
	})
	return marshal(encrypted)
}

func (b *Bridge) ChatJID(threadID int64, isGroup bool) string {
	server := types.MessengerServer
	if isGroup {
		server = types.GroupServer
	}
	return types.NewJID(strconv.FormatInt(threadID, 10), server).String()
}

func (b *Bridge) GetDeviceData() (string, error) {
	client, _, err := b.snapshot()
	if err != nil {
		return "", err
	}
	if client.DeviceStore == nil {
		return "", errors.New("Messenger E2EE device store is unavailable")
	}
	return client.DeviceStore.GetDeviceData()
}

func (b *Bridge) GetHistoryDeviceData() (string, error) {
	b.historyMu.Lock()
	defer b.historyMu.Unlock()
	if b.historyDevice == nil {
		return "", nil
	}
	data, err := json.Marshal(b.historyDevice)
	return string(data), err
}

func (b *Bridge) secureHistoryClient(client *bridge.Client) (*securehistory.Client, error) {
	if client.Messagix == nil {
		return nil, errors.New("Messenger session is not connected")
	}
	history := client.Messagix.GetSecureHistoryClient()
	if history == nil {
		return nil, errors.New("Messenger Secure Storage is unavailable for this session")
	}
	return history, nil
}

func (b *Bridge) GetSecureStorageStatus() (string, error) {
	client, _, err := b.snapshot()
	if err != nil {
		return "", err
	}
	if !client.IsE2EEConnected() {
		return "", errors.New("Messenger E2EE device is not connected")
	}
	history, err := b.secureHistoryClient(client)
	if err != nil {
		return "", err
	}
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()
	backup, err := history.GetBackup(ctx)
	if errors.Is(err, securehistory.ErrNoBackup) {
		return marshal(map[string]any{"hasBackup": false, "hasPIN": false, "historyRestored": false})
	}
	if err != nil {
		return "", err
	}
	b.historyMu.Lock()
	device := b.historyDevice
	b.historyMu.Unlock()
	return marshal(map[string]any{
		"hasBackup":         true,
		"hasPIN":            backup.HasPIN(),
		"virtualDevices":    len(backup.Devices),
		"historyRestored":   device != nil && device.Enrollment == nil,
		"enrollmentPending": device != nil && device.Enrollment != nil,
	})
}

func (b *Bridge) RestorePIN(pin string) (string, error) {
	pin = strings.TrimSpace(pin)
	if len(pin) != 6 {
		return "", errors.New("Messenger Secure Storage PIN must contain six digits")
	}
	for _, digit := range pin {
		if digit < '0' || digit > '9' {
			return "", errors.New("Messenger Secure Storage PIN must contain six digits")
		}
	}
	client, _, err := b.snapshot()
	if err != nil {
		return "", err
	}
	if !client.IsE2EEConnected() {
		return "", errors.New("Messenger E2EE device is not connected")
	}
	history, err := b.secureHistoryClient(client)
	if err != nil {
		return "", err
	}
	ctx, cancel := context.WithTimeout(context.Background(), 90*time.Second)
	defer cancel()
	backup, err := history.GetBackup(ctx)
	if errors.Is(err, securehistory.ErrNoBackup) {
		return marshal(map[string]any{"status": "no_backup"})
	}
	if err != nil {
		return "", err
	}
	if !backup.HasPIN() {
		return marshal(map[string]any{"status": "pin_not_enabled"})
	}
	b.historyMu.Lock()
	existing := b.historyDevice
	b.historyMu.Unlock()
	if existing != nil {
		if existing.Enrollment != nil {
			result, retryErr := b.retryHistoryEnrollment(ctx, history, existing)
			if retryErr != nil {
				return "", retryErr
			}
			var state map[string]any
			if err = json.Unmarshal([]byte(result), &state); err != nil {
				return "", fmt.Errorf("parse pending Secure Storage enrollment result: %w", err)
			}
			// Retrying an existing enrollment does not validate the newly entered PIN.
			state["pinVerified"] = false
			return marshal(state)
		}
		// Local history-device state is already enrolled. Do not report a PIN
		// verification merely because recovery is no longer required.
		return marshal(map[string]any{"status": "already_restored", "pinVerified": false})
	}
	if client.DeviceStore == nil || client.DeviceStore.Device == nil || client.DeviceStore.Device.IdentityKey == nil {
		return "", errors.New("Messenger Signal identity is unavailable for Secure Storage enrollment")
	}
	recovery, err := history.RecoverPIN(ctx, backup, pin)
	if err != nil {
		var recoveryErr *securehistory.RecoveryError
		if errors.As(err, &recoveryErr) {
			return marshal(map[string]any{
				"status": "invalid_pin",
				"attemptsRemaining": recoveryErr.AttemptsRemaining,
			})
		}
		if errors.Is(err, securehistory.ErrNoPINBackup) {
			return marshal(map[string]any{"status": "pin_not_enabled"})
		}
		if errors.Is(err, securehistory.ErrRecoveryUnavailable) {
			return marshal(map[string]any{"status": "recovery_unavailable"})
		}
		return "", err
	}
	if recovery == nil || len(recovery.Code) == 0 {
		return "", errors.New("Messenger Secure Storage returned an empty recovery result")
	}
	defer wipe(recovery.Code)
	virtualDevice, err := history.GetVirtualDevice(ctx, backup, client.FBID, recovery.Code)
	if err != nil {
		return "", err
	}
	epochs, err := virtualDevice.DeriveEpochs()
	if err != nil {
		return "", err
	}
	enrollment, err := virtualDevice.PrepareDevice(backup.ID, history.RegistrationID, client.DeviceStore.Device.IdentityKey, epochs)
	if err != nil {
		return "", err
	}
	if enrollment == nil || enrollment.Device == nil || enrollment.Info == nil {
		return "", errors.New("Messenger Secure Storage produced an incomplete device enrollment")
	}
	enrollment.Device.Enrollment = enrollment.Info
	b.historyMu.Lock()
	b.historyDevice = enrollment.Device
	b.historyMu.Unlock()
	device, err := history.AddDevice(ctx, enrollment)
	if err != nil {
		return marshal(map[string]any{"status": "enrollment_pending", "retryable": true, "pinVerified": true})
	}
	b.historyMu.Lock()
	b.historyDevice = device
	b.historyMu.Unlock()
	return marshal(map[string]any{"status": "restored", "pinVerified": true})
}

func (b *Bridge) retryHistoryEnrollment(ctx context.Context, history *securehistory.Client, device *securehistory.Device) (string, error) {
	if device == nil || device.Enrollment == nil {
		return "", errors.New("there is no pending Messenger Secure Storage enrollment")
	}
	enrollment := &securehistory.Enrollment{Device: device, Info: device.Enrollment}
	restored, err := history.AddDevice(ctx, enrollment)
	if err != nil {
		return marshal(map[string]any{"status": "enrollment_pending", "retryable": true, "pinVerified": false})
	}
	b.historyMu.Lock()
	b.historyDevice = restored
	b.historyMu.Unlock()
	return marshal(map[string]any{"status": "restored", "pinVerified": false})
}

func (b *Bridge) RetryHistoryEnrollment() (string, error) {
	client, _, err := b.snapshot()
	if err != nil {
	return "", err
	}
	history, err := b.secureHistoryClient(client)
	if err != nil {
		return "", err
	}
	ctx, cancel := context.WithTimeout(context.Background(), 60*time.Second)
	defer cancel()
	b.historyMu.Lock()
	device := b.historyDevice
	b.historyMu.Unlock()
	return b.retryHistoryEnrollment(ctx, history, device)
}

func (b *Bridge) FetchHistory(threadID, serverThreadKey string, isGroup bool, beforeTimestamp int64, count int) (string, error) {
	client, _, err := b.snapshot()
	if err != nil {
		return "", err
	}
	if !client.IsE2EEConnected() {
		return "", errors.New("Messenger E2EE device is not connected")
	}
	threadKey, err := strconv.ParseInt(threadID, 10, 64)
	if err != nil || threadKey <= 0 {
		return "", errors.New("invalid Messenger thread ID")
	}
	if count <= 0 || count > 100 {
		count = 50
	}
	if beforeTimestamp <= 0 {
		beforeTimestamp = (1 << 48) - 1
	}
	history, err := b.secureHistoryClient(client)
	if err != nil {
		return "", err
	}
	ctx, cancel := context.WithTimeout(context.Background(), 90*time.Second)
	defer cancel()
	b.historyMu.Lock()
	device := b.historyDevice
	b.historyMu.Unlock()
	if device == nil || device.Enrollment != nil {
		return "", errors.New("Messenger Secure Storage history device is not enrolled")
	}
	page, err := bridge.FetchArchiveMessages(ctx, history, device, threadID, serverThreadKey, true, beforeTimestamp, count)
	if err != nil {
		return "", err
	}
	if page == nil || page.Range == nil {
		return "", errors.New("Messenger Secure Storage returned an incomplete history range")
	}
	updated, err := device.WithEpochs(page.Epochs)
	if err != nil {
		return "", err
	}
	b.historyMu.Lock()
	b.historyDevice = updated
	b.historyMu.Unlock()
	decrypted := page.Decrypt(ctx, updated, threadID, client.FBID, isGroup)
	messages := make([]*bridge.E2EEMessage, 0, len(decrypted))
	decodeErrors := 0
	for _, archived := range decrypted {
		message, decodeErr := client.DecodeArchiveMessage(archived, threadID, isGroup)
		if decodeErr != nil {
			decodeErrors++
			continue
		}
		if message != nil {
			messages = append(messages, message)
		}
	}
	sort.SliceStable(messages, func(i, j int) bool { return messages[i].TimestampMs < messages[j].TimestampMs })
	result := historyPage{
		Messages:      messages,
		Before:        page.Range.Before,
		After:         page.Range.After,
		HasMoreBefore: page.Range.HasMoreBefore != nil && *page.Range.HasMoreBefore,
		HasMoreAfter:  page.Range.HasMoreAfter != nil && *page.Range.HasMoreAfter,
		DecodeErrors:  decodeErrors,
	}
	return marshal(result)
}

// MarkRead sends a Messenger local-sync read watermark for a Facebook thread.
func (b *Bridge) MarkRead(threadID, watermarkTs int64) error {
	if threadID <= 0 {
		return errors.New("a valid Facebook thread ID is required")
	}
	if watermarkTs <= 0 {
		return errors.New("a valid read watermark timestamp is required")
	}
	client, _, err := b.snapshot()
	if err != nil {
		return err
	}
	return client.MarkRead(threadID, watermarkTs)
}

func (b *Bridge) SendText(threadID int64, isGroup bool, text, replyToID, replyToSenderJID string) (string, error) {
	if threadID <= 0 || strings.TrimSpace(text) == "" {
		return "", errors.New("a thread ID and non-empty message text are required")
	}
	client, _, err := b.snapshot()
	if err != nil {
		return "", err
	}
	if !client.IsE2EEConnected() {
		return "", errors.New("Messenger E2EE device is not connected")
	}
	chatJID := b.ChatJID(threadID, isGroup)
	result, err := client.SendMessage(&bridge.SendMessageOptions{
		ThreadID:             threadID,
		Text:                 text,
		IsE2EE:               true,
		E2EEChatJID:          chatJID,
		E2EEReplyToID:        replyToID,
		E2EEReplyToSenderJID: replyToSenderJID,
	})
	if err != nil {
		return "", err
	}
	return marshal(result)
}

func (b *Bridge) SendMedia(threadID int64, isGroup bool, mediaType string, data []byte, mimeType, filename, caption string, width, height, duration int, replyToID, replyToSenderJID string) (string, error) {
	if threadID <= 0 || len(data) == 0 { return "", errors.New("a valid thread ID and non-empty media are required") }
	if len(data) > 20*1024*1024 { return "", errors.New("encrypted media exceeds the 20 MB app limit") }
	client, _, err := b.snapshot()
	if err != nil { return "", err }
	if !client.IsE2EEConnected() { return "", errors.New("Messenger E2EE device is not connected") }
	chatJID := b.ChatJID(threadID, isGroup)
	var result *bridge.SendMessageResult
	switch strings.ToLower(strings.TrimSpace(mediaType)) {
	case "image":
		result, err = client.SendE2EEImage(&bridge.SendE2EEImageOptions{ChatJID: chatJID, Data: data, MimeType: mimeType, Caption: caption, Width: width, Height: height, ReplyToID: replyToID, ReplyToSenderJID: replyToSenderJID})
	case "video":
		result, err = client.SendE2EEVideo(&bridge.SendE2EEVideoOptions{ChatJID: chatJID, Data: data, MimeType: mimeType, Caption: caption, Width: width, Height: height, Duration: duration, ReplyToID: replyToID, ReplyToSenderJID: replyToSenderJID})
	case "audio", "voice":
		result, err = client.SendE2EEAudio(&bridge.SendE2EEAudioOptions{ChatJID: chatJID, Data: data, MimeType: mimeType, Duration: duration, PTT: strings.EqualFold(mediaType, "voice"), ReplyToID: replyToID, ReplyToSenderJID: replyToSenderJID})
	case "sticker":
		result, err = client.SendE2EESticker(&bridge.SendE2EEStickerOptions{ChatJID: chatJID, Data: data, MimeType: mimeType, Width: width, Height: height, ReplyToID: replyToID, ReplyToSenderJID: replyToSenderJID})
	case "file", "document":
		result, err = client.SendE2EEDocument(&bridge.SendE2EEDocumentOptions{ChatJID: chatJID, Data: data, Filename: filename, MimeType: mimeType, ReplyToID: replyToID, ReplyToSenderJID: replyToSenderJID})
	default:
		return "", fmt.Errorf("unsupported encrypted media type %q", mediaType)
	}
	if err != nil { return "", err }
	return marshal(result)
}

func (b *Bridge) DownloadMedia(optionsJSON string) ([]byte, error) {
	client, _, err := b.snapshot()
	if err != nil {
		return nil, err
	}
	var options bridge.DownloadE2EEMediaOptions
	if err = json.Unmarshal([]byte(optionsJSON), &options); err != nil {
		return nil, fmt.Errorf("invalid E2EE media options: %w", err)
	}
	result, err := client.DownloadE2EEMedia(&options)
	if err != nil {
		return nil, err
	}
	return result.Data, nil
}

func (b *Bridge) NextEvent(timeoutMs int64) string {
	client, _, err := b.snapshot()
	if err != nil {
		return ""
	}
	if timeoutMs <= 0 || timeoutMs > 30000 {
		timeoutMs = 25000
	}
	timer := time.NewTimer(time.Duration(timeoutMs) * time.Millisecond)
	defer timer.Stop()
	for {
		select {
		case event, ok := <-client.Events():
			if !ok || event == nil {
				return ""
			}
			if event.Type == bridge.EventDeviceDataChanged {
				return marshalString(map[string]any{"type": string(event.Type), "timestamp": event.Timestamp})
			}
			if event.Type == bridge.EventTypeRaw {
				continue
			}
			switch event.Type {
			case bridge.EventTypeReady, bridge.EventTypeReconnected, bridge.EventTypeDisconnected,
				bridge.EventTypeError, bridge.EventTypeE2EEConnected, bridge.EventTypeE2EEMessage,
				bridge.EventTypeE2EEReaction, bridge.EventTypeE2EEReceipt:
				return marshalString(event)
			default:
				continue
			}
		case <-timer.C:
			return ""
		}
	}
}

func (b *Bridge) Close() {
	b.mu.Lock()
	client := b.client
	b.client = nil
	b.expectedUserID = 0
	b.mu.Unlock()
	if client != nil {
		client.Disconnect()
	}
	b.historyMu.Lock()
	b.historyDevice = nil
	b.historyMu.Unlock()
}

func marshal(value any) (string, error) {
	data, err := json.Marshal(value)
	return string(data), err
}

func marshalString(value any) string {
	data, err := json.Marshal(value)
	if err != nil {
		return ""
	}
	return string(data)
}

func wipe(value []byte) {
	for index := range value {
		value[index] = 0
	}
}
