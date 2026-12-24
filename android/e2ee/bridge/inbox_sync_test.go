package bridge

import (
	"context"
	"strings"
	"testing"

	"go.mau.fi/mautrix-meta/pkg/messagix/socket"
	"go.mau.fi/mautrix-meta/pkg/messagix/table"
)

type fakeInboxThreadPage struct {
	table       *table.LSTable
	nextMinKey  int64
	hasMore     bool
}

type fakeInboxThreadSyncer struct {
	keyStore       *socket.KeyStoreData
	initialGroup   int64
	fetchGroups    []int64
	waitRangeGroup []int64
	generation     uint64
	pages          []fakeInboxThreadPage
	nextPage       int
}

func (f *fakeInboxThreadSyncer) WaitForInitialThreadRange(_ context.Context, syncGroup int64) error {
	f.initialGroup = syncGroup
	return nil
}

func (f *fakeInboxThreadSyncer) GetSyncGroupKeyStore(syncGroup int64) *socket.KeyStoreData {
	if syncGroup != 95 {
		return nil
	}
	return f.keyStore
}

func (f *fakeInboxThreadSyncer) ThreadRangeGeneration(syncGroup int64) uint64 {
	if syncGroup != 95 {
		return 0
	}
	return f.generation
}

func (f *fakeInboxThreadSyncer) FetchMoreThreads(_ context.Context, syncGroup int64) (*socket.KeyStoreData, *table.LSTable, error) {
	f.fetchGroups = append(f.fetchGroups, syncGroup)
	if f.nextPage >= len(f.pages) {
		return nil, nil, nil
	}
	page := f.pages[f.nextPage]
	f.nextPage++
	f.keyStore.MinThreadKey = page.nextMinKey
	f.keyStore.HasMoreBefore = page.hasMore
	f.generation++
	return f.keyStore, page.table, nil
}

func (f *fakeInboxThreadSyncer) WaitForThreadRange(_ context.Context, syncGroup int64, generation uint64) error {
	f.waitRangeGroup = append(f.waitRangeGroup, syncGroup)
	if syncGroup != 95 || f.generation <= generation {
		return context.DeadlineExceeded
	}
	return nil
}

func TestSyncInboxThreadsUsesDedicatedE2EESyncGroup(t *testing.T) {
	client := &Client{threadCache: make(map[int64]*Thread)}
	messenger := &fakeInboxThreadSyncer{
		keyStore: &socket.KeyStoreData{MinThreadKey: 100, HasMoreBefore: true},
		pages: []fakeInboxThreadPage{{
			table: &table.LSTable{
				LSDeleteThenInsertThread: []*table.LSDeleteThenInsertThread{{
					ThreadKey: 12345, ThreadType: table.ThreadType(7), ThreadName: "Encrypted direct",
				}},
			},
			nextMinKey: 50,
			hasMore:    false,
		}},
	}

	pages, err := client.syncInboxThreads(context.Background(), messenger)
	if err != nil {
		t.Fatalf("syncInboxThreads() error = %v", err)
	}
	if pages != 1 {
		t.Fatalf("syncInboxThreads() pages = %d, want 1", pages)
	}
	if messenger.initialGroup != 95 {
		t.Fatalf("initial range sync group = %d, want 95", messenger.initialGroup)
	}
	if len(messenger.fetchGroups) != 1 || messenger.fetchGroups[0] != 95 {
		t.Fatalf("fetch sync groups = %v, want [95]", messenger.fetchGroups)
	}
	if len(messenger.waitRangeGroup) != 1 || messenger.waitRangeGroup[0] != 95 {
		t.Fatalf("range wait sync groups = %v, want [95]", messenger.waitRangeGroup)
	}
	if got := client.GetThreadType(12345); got != 7 {
		t.Fatalf("cached E2EE thread type = %d, want 7", got)
	}
}

func TestSyncInboxThreadsReportsStalledE2EERange(t *testing.T) {
	client := &Client{threadCache: make(map[int64]*Thread)}
	messenger := &fakeInboxThreadSyncer{
		keyStore: &socket.KeyStoreData{MinThreadKey: 100, HasMoreBefore: true},
		pages: []fakeInboxThreadPage{{
			table:      &table.LSTable{},
			nextMinKey: 100,
			hasMore:    true,
		}},
	}

	_, err := client.syncInboxThreads(context.Background(), messenger)
	if err == nil || !strings.Contains(err.Error(), "pagination stalled") {
		t.Fatalf("syncInboxThreads() error = %v, want pagination stalled error", err)
	}
}

func TestCacheThreadTableIncludesNativeE2EERowTypes(t *testing.T) {
	client := &Client{threadCache: make(map[int64]*Thread)}
	tbl := &table.LSTable{
		LSDeleteThenInsertThread: []*table.LSDeleteThenInsertThread{{
			ThreadKey: 34567, ThreadType: table.ThreadType(15), ThreadName: "Hybrid encrypted thread",
		}},
		LSUpdateOrInsertThread: []*table.LSUpdateOrInsertThread{{
			ThreadKey: 12345, ThreadType: table.ThreadType(8), ThreadName: "Encrypted group",
			LastActivityTimestampMs: 200, Snippet: "latest",
		}},
		LSVerifyThreadExists: []*table.LSVerifyThreadExists{{
			ThreadKey: 23456, ThreadType: table.ThreadType(13),
		}},
		LSVerifyHybridThreadExists: []*table.LSVerifyHybridThreadExists{{
			ThreadKey: 34567, ThreadJID: 45678, ThreadType: table.ThreadType(15),
			LastActivityTimestampMS: 300,
		}},
		LSUpdateThreadAuthorityAndMappingWithOTIDFromJID: []*table.LSUpdateThreadAuthorityAndMappingWithOTIDFromJID{{
			ThreadKey: 34567, ThreadJID: 45679,
		}},
	}

	client.cacheThreadTable(tbl)
	for id, want := range map[int64]int{12345: 8, 23456: 13, 45678: 15, 45679: 15} {
		if got := client.GetThreadType(id); got != int64(want) {
			t.Errorf("GetThreadType(%d) = %d, want %d", id, got, want)
		}
	}
	threads := client.GetThreads()
	if len(threads) != 3 {
		t.Fatalf("GetThreads returned %d unique conversations, want 3: %+v", len(threads), threads)
	}
	var hybrid *Thread
	for _, thread := range threads {
		if thread.ServerThreadKey == 34567 { hybrid = thread; break }
	}
	if hybrid == nil || hybrid.ID != 45679 {
		t.Fatalf("preferred hybrid thread alias = %+v, want JID 45679 / server key 34567", hybrid)
	}
}
