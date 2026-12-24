package mobile

import "testing"

func TestIsE2EEThreadType(t *testing.T) {
	bridge := &Bridge{}
	tests := []struct {
		threadType int64
		want       bool
	}{
		{0, false},
		{1, false},
		{2, false},
		{3, false},
		{7, true},  // Messenger Tincan one-to-one
		{8, true},  // Messenger Tincan group
		{10, false},
		{11, false},
		{13, true}, // Messenger Tincan disappearing one-to-one
		{15, true}, // Encrypted over WhatsApp one-to-one
		{16, true}, // Encrypted over WhatsApp group
		{18, false},
	}
	for _, test := range tests {
		if got := bridge.IsE2EEThreadType(test.threadType); got != test.want {
			t.Errorf("IsE2EEThreadType(%d) = %t, want %t", test.threadType, got, test.want)
		}
	}
}

func TestIsGroupThreadType(t *testing.T) {
	bridge := &Bridge{}
	tests := []struct {
		threadType int64
		want       bool
	}{
		{7, false},
		{8, true},
		{13, false},
		{15, false},
		{16, true},
	}
	for _, test := range tests {
		if got := bridge.IsGroupThreadType(test.threadType); got != test.want {
			t.Errorf("IsGroupThreadType(%d) = %t, want %t", test.threadType, got, test.want)
		}
	}
}

func TestValidateMessengerCookieHeader(t *testing.T) {
	if err := validateMessengerCookieHeader("c_user=123; xs=session; datr=device", "123"); err != nil {
		t.Fatalf("valid Messenger cookie header rejected: %v", err)
	}
	if err := validateMessengerCookieHeader("c_user=123; xs=session", "123"); err == nil {
		t.Fatal("cookie header without required datr cookie was accepted")
	}
	if err := validateMessengerCookieHeader("c_user=456; xs=session; datr=device", "123"); err == nil {
		t.Fatal("cookie header for a different account was accepted")
	}
}
