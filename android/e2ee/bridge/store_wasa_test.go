package bridge

import (
	"context"
	"testing"

	waTypes "go.mau.fi/whatsmeow/types"
)

func TestWASARootSecretIDPersistsInDeviceData(t *testing.T) {
	ctx := context.Background()
	store, err := NewDeviceStoreMemoryOnly()
	if err != nil {
		t.Fatalf("create memory device store: %v", err)
	}
	chat := waTypes.NewJID("123456789", waTypes.MessengerServer)
	want := waTypes.MessageID("message-secret-root")
	if err = store.PutWASARootSecretID(ctx, chat, want); err != nil {
		t.Fatalf("store WASA root secret ID: %v", err)
	}
	data, err := store.GetDeviceData()
	if err != nil {
		t.Fatalf("serialize device data: %v", err)
	}
	reloaded, err := NewDeviceStoreFromData(data)
	if err != nil {
		t.Fatalf("reload device data: %v", err)
	}
	got, err := reloaded.GetWASARootSecretID(ctx, chat)
	if err != nil {
		t.Fatalf("read WASA root secret ID: %v", err)
	}
	if got != want {
		t.Fatalf("WASA root secret ID mismatch: got %q, want %q", got, want)
	}
}
