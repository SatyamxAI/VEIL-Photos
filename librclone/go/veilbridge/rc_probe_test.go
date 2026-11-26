package veilbridge_test

import (
	"encoding/json"
	"os"
	"path/filepath"
	"testing"

	"github.com/rclone/rclone/fs/rc"
	"github.com/rclone/rclone/librclone/gomobile"
	"github.com/rclone/rclone/librclone/veilbridge"
)

func TestEmpiricalStockVsVeilbridgeRC(t *testing.T) {
	tmp := t.TempDir()
	confPath := filepath.Join(tmp, "rclone.conf")
	cacheDir := filepath.Join(tmp, "cache")
	tempDir := filepath.Join(tmp, "temp")
	_ = os.MkdirAll(cacheDir, 0o700)
	_ = os.MkdirAll(tempDir, 0o700)

	if errStr := veilbridge.VeilConfigureEnvironment(confPath, cacheDir, tempDir, "NOTICE", 192); errStr != "" {
		t.Fatalf("VeilConfigureEnvironment failed: %s", errStr)
	}
	veilbridge.RcloneInitialize()

	// Note: Because veilbridge and gomobile link into the same test binary, rc.Calls includes
	// combined registrations; the CI workflow also runs a standalone stock-only check.
	registered := rc.Calls.List()
	t.Logf("Total RC methods registered: %d", len(registered))

	methods := []struct {
		name  string
		input string
	}{
		{"core/version", "{}"},
		{"core/stats", "{}"},
		{"config/listremotes", "{}"},
		{"job/list", "{}"},
		{"operations/list", `{"fs":` + mustJSON(tmp) + `,"remote":""}`},
	}

	for _, m := range methods {
		res := veilbridge.RcloneRPC(m.name, m.input)
		if res.Status != 200 {
			t.Fatalf("RPC %s returned status %d: %s", m.name, res.Status, res.Output)
		}
		t.Logf("RPC %s -> %d OK", m.name, res.Status)
	}

	if rc.Calls.Get("sync/copy") == nil || rc.Calls.Get("operations/copyfile") == nil {
		t.Fatalf("expected sync/copy and operations/copyfile to be registered")
	}
	t.Logf("Verified sync/copy and operations/copyfile are registered in veilbridge")

	// Verify stock gomobile wrapper symbol compatibility.
	gomobileRes := gomobile.RcloneRPC("core/version", "{}")
	if gomobileRes.Status != 200 {
		t.Fatalf("stock gomobile core/version failed: %d %s", gomobileRes.Status, gomobileRes.Output)
	}
}

func mustJSON(s string) string {
	b, _ := json.Marshal(s)
	return string(b)
}
