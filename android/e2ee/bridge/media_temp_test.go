package bridge

import (
	"errors"
	"os"
	"path/filepath"
	"testing"
)

func TestCreateE2EEMediaTempFileUsesConfiguredDirectoryAndLimit(t *testing.T) {
	directory := t.TempDir()
	file, err := createE2EEMediaTempFile(directory, 16)
	if err != nil {
		t.Fatalf("createE2EEMediaTempFile() error = %v", err)
	}
	path := file.Name()
	defer func() {
		_ = file.Close()
		_ = os.Remove(path)
	}()

	if filepath.Dir(path) != directory {
		t.Fatalf("temporary file directory = %q, want %q", filepath.Dir(path), directory)
	}
	if _, err = file.Write(make([]byte, 16)); err != nil {
		t.Fatalf("write within media limit: %v", err)
	}
	if _, err = file.Write([]byte{1}); !errors.Is(err, errDownloadedMediaTooLarge) {
		t.Fatalf("write beyond media limit error = %v, want %v", err, errDownloadedMediaTooLarge)
	}
}
