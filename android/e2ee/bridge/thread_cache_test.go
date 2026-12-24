package bridge

import (
	"encoding/json"
	"testing"

	"go.mau.fi/mautrix-meta/pkg/messagix/securehistory"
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


func TestCacheThreadTablePreservesHybridServerKeyAndParticipantName(t *testing.T) {
	client := &Client{FBID: 999, threadCache: make(map[int64]*Thread), contactCache: make(map[int64]string)}
	tbl := &table.LSTable{
		LSDeleteThenInsertThread: []*table.LSDeleteThenInsertThread{{ThreadKey: 1001, ThreadType: table.ThreadType(15)}},
		LSUpdateThreadAuthorityAndMappingWithOTIDFromJID: []*table.LSUpdateThreadAuthorityAndMappingWithOTIDFromJID{{ThreadJID: 2002, ThreadKey: 1001}},
		LSVerifyContactParticipantExist: []*table.LSVerifyContactParticipantExist{{ContactID: 3003, ThreadKey: 1001, Name: "Alice Example"}},
	}
	client.cacheThreadTable(tbl)
	threads := client.GetThreads()
	if len(threads) != 1 { t.Fatalf("hybrid thread cache has %d rows, want 1: %+v", len(threads), threads) }
	thread := threads[0]
	if thread.ID != 2002 || thread.ServerThreadKey != 1001 {
		t.Fatalf("hybrid IDs = jid:%d server:%d, want jid:2002 server:1001", thread.ID, thread.ServerThreadKey)
	}
	if thread.Name != "Alice Example" { t.Fatalf("thread name = %q, want participant name", thread.Name) }
	if len(thread.Participants) != 1 || thread.Participants[0].UserID != 3003 || thread.Participants[0].Name != "Alice Example" {
		t.Fatalf("participant metadata not cached: %+v", thread.Participants)
	}
}

func TestCacheThreadTableAppliesLateParticipantName(t *testing.T) {
	client := &Client{FBID: 999}
	client.cacheThreadTable(&table.LSTable{
		LSVerifyContactParticipantExist: []*table.LSVerifyContactParticipantExist{
			{ContactID: 3003, ThreadKey: 1001, Name: "Alice Example"},
		},
	})
	client.cacheThread(&Thread{ID: 2002, ServerThreadKey: 1001, Type: 15, Participants: []ThreadParticipant{{UserID: 3003}}})
	threads := client.GetThreads()
	if len(threads) != 1 { t.Fatalf("thread cache has %d rows, want 1", len(threads)) }
	if threads[0].Name != "Alice Example" { t.Fatalf("thread name = %q, want Alice Example", threads[0].Name) }
	if len(threads[0].Participants) != 1 || threads[0].Participants[0].Name != "Alice Example" {
		t.Fatalf("late participant name was not applied: %+v", threads[0].Participants)
	}
}

func TestCacheThreadTableUpdatesBlankParticipantName(t *testing.T) {
	client := &Client{FBID: 999, threadCache: map[int64]*Thread{
		2002: {ID: 2002, ServerThreadKey: 1001, Type: 15, Participants: []ThreadParticipant{{UserID: 3003}}},
	}}
	client.cacheThreadTable(&table.LSTable{
		LSVerifyContactParticipantExist: []*table.LSVerifyContactParticipantExist{
			{ContactID: 3003, ThreadKey: 1001, Name: "Alice Example"},
		},
	})
	thread := client.GetThreads()[0]
	if thread.Participants[0].Name != "Alice Example" { t.Fatalf("participant name = %q, want Alice Example", thread.Participants[0].Name) }
}

func TestCacheThreadTableAppliesContactNameArrivingAfterParticipantRow(t *testing.T) {
    client := &Client{FBID: 999, threadCache: map[int64]*Thread{
        2002: {ID: 2002, ServerThreadKey: 1001, Type: 15, Name: "Messenger conversation",
            Participants: []ThreadParticipant{{UserID: 3003}}},
    }, contactCache: make(map[int64]string)}
    client.cacheThreadTable(&table.LSTable{
        LSDeleteThenInsertContact: []*table.LSDeleteThenInsertContact{
            {Id: 3003, Name: "Alice Example"},
        },
    })
    threads := client.GetThreads()
    if len(threads) != 1 { t.Fatalf("thread cache has %d rows, want 1", len(threads)) }
    if threads[0].Participants[0].Name != "Alice Example" {
        t.Fatalf("late contact name = %q, want Alice Example", threads[0].Participants[0].Name)
    }
    if threads[0].Name != "Alice Example" {
        t.Fatalf("direct thread title = %q, want Alice Example", threads[0].Name)
    }
}

func TestCacheThreadTableAppliesContactNameWhenParticipantAndContactArriveBeforeThread(t *testing.T) {
    client := &Client{FBID: 999}
    client.cacheThreadTable(&table.LSTable{
        LSVerifyContactParticipantExist: []*table.LSVerifyContactParticipantExist{
            {ContactID: 3003, ThreadKey: 1001},
        },
    })
    client.cacheThreadTable(&table.LSTable{
        LSDeleteThenInsertContact: []*table.LSDeleteThenInsertContact{
            {Id: 3003, Name: "Alice Example"},
        },
    })
    client.cacheThread(&Thread{ID: 2002, ServerThreadKey: 1001, Type: 15, Name: "Messenger conversation"})
    threads := client.GetThreads()
    if len(threads) != 1 { t.Fatalf("thread cache has %d rows, want 1", len(threads)) }
    if threads[0].Name != "Alice Example" {
        t.Fatalf("thread title = %q, want Alice Example", threads[0].Name)
    }
    if len(threads[0].Participants) != 1 || threads[0].Participants[0].Name != "Alice Example" {
        t.Fatalf("participant was not resolved from late contact row: %+v", threads[0].Participants)
    }
}

func TestBuildArchiveRangePayloadSeparatesHybridThreadIdentifiers(t *testing.T) {
	device := &securehistory.Device{
		ID: "device-id", BackupID: "backup-id", MailboxRootKey: []byte("mailbox-root-key"),
		OCMFClientState: []byte("ocmf-state"), Epochs: map[string]securehistory.Epoch{"epoch-1": {ID: "epoch-1"}},
	}
	raw, err := buildArchiveRangePayload(device, "2002", "1001", true, 0, 50)
	if err != nil { t.Fatalf("buildArchiveRangePayload returned error: %v", err) }
	var payload struct {
		RestoreContext struct { ActThreadID string `json:"act_thread_id"` } `json:"restore_context"`
		Success struct { ServerThreadKey int64 `json:"server_thread_key"` } `json:"success"`
	}
	if err = json.Unmarshal(raw, &payload); err != nil { t.Fatalf("unmarshal archive payload: %v", err) }
	if payload.RestoreContext.ActThreadID != "2002" || payload.Success.ServerThreadKey != 1001 {
		t.Fatalf("archive IDs = act:%q server:%d, want act:2002 server:1001", payload.RestoreContext.ActThreadID, payload.Success.ServerThreadKey)
	}
}
