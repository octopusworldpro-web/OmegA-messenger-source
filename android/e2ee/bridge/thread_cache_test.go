package bridge

import (
	"testing"

	waTypes "go.mau.fi/whatsmeow/types"
	"go.mau.fi/mautrix-meta/pkg/messagix/table"
)

func TestGetThreadTypeReturnsCachedMessengerType(t *testing.T) {
	client := &Client{
		threadCache: map[int64]*Thread{
			12345: {ID: 12345, Type: 7},
			67890: {ID: 67890, Type: 8},
		},
	}
	if got := client.GetThreadType(12345); got != 7 {
		t.Fatalf("GetThreadType(12345) = %d, want 7", got)
	}
	if got := client.GetThreadType(67890); got != 8 {
		t.Fatalf("GetThreadType(67890) = %d, want 8", got)
	}
	if got := client.GetThreadType(99999); got != 0 {
		t.Fatalf("GetThreadType(99999) = %d, want 0 for uncached thread", got)
	}
}

func TestCacheThreadRowsIncludesNativeEncryptedTypes(t *testing.T) {
	client := &Client{}
	cached := client.cacheThreadRows([]*table.LSDeleteThenInsertThread{
		{ThreadKey: 12345, ThreadType: table.ThreadType(7), ThreadName: "Direct"},
		{ThreadKey: 67890, ThreadType: table.ThreadType(8), ThreadName: "Group"},
		nil,
		{ThreadKey: 0, ThreadType: table.ThreadType(13)},
	})
	if cached != 2 {
		t.Fatalf("cacheThreadRows() = %d, want 2", cached)
	}
	if got := client.GetThreadType(12345); got != 7 {
		t.Fatalf("direct thread type = %d, want 7", got)
	}
	if got := client.GetThreadType(67890); got != 8 {
		t.Fatalf("group thread type = %d, want 8", got)
	}
}

func TestCacheE2EEThreadFromJIDCreatesDirectAndGroup(t *testing.T) {
	client := &Client{}
	client.cacheE2EEThreadFromJID(waTypes.JID{User: "12345", Server: waTypes.MessengerServer}, 100)
	client.cacheE2EEThreadFromJID(waTypes.JID{User: "67890", Server: waTypes.GroupServer}, 200)

	if got := client.GetThreadType(12345); got != 7 {
		t.Fatalf("direct E2EE thread type = %d, want 7", got)
	}
	if got := client.GetThreadType(67890); got != 8 {
		t.Fatalf("group E2EE thread type = %d, want 8", got)
	}
}

func TestCacheE2EEThreadFromJIDPreservesKnownEncryptedSubtype(t *testing.T) {
	client := &Client{threadCache: map[int64]*Thread{
		12345: {ID: 12345, Type: 13, Name: "Existing"},
	}}
	client.cacheE2EEThreadFromJID(waTypes.JID{User: "12345", Server: waTypes.MessengerServer}, 300)
	if got := client.GetThreadType(12345); got != 13 {
		t.Fatalf("existing encrypted subtype = %d, want 13", got)
	}
	threads := client.GetThreads()
	if len(threads) != 1 || threads[0].LastActivityTimestampMs != 300 {
		t.Fatalf("live E2EE event did not update existing thread activity: %+v", threads)
	}
}
