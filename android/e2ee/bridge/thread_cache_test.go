package bridge

import "testing"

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
