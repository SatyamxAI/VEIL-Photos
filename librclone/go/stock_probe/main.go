package main

import (
	"fmt"
	"os"
	"path/filepath"

	"github.com/rclone/rclone/fs/rc"
	"github.com/rclone/rclone/librclone/gomobile"
)

func main() {
	tmp, _ := os.MkdirTemp("", "veil-stock-probe-*")
	defer os.RemoveAll(tmp)
	_ = os.Setenv("RCLONE_CONFIG", filepath.Join(tmp, "rclone.conf"))
	_ = os.Setenv("RCLONE_LOG_LEVEL", "NOTICE")

	gomobile.RcloneInitialize()
	fmt.Printf("Stock gomobile registered RC methods count: %d\n", len(rc.Calls.List()))
	checks := []struct {
		method string
		input  string
	}{
		{"core/version", "{}"},
		{"core/stats", "{}"},
		{"config/listremotes", "{}"},
		{"job/list", "{}"},
		{"operations/list", fmt.Sprintf(`{"fs":%q,"remote":""}`, tmp)},
		{"operations/copyfile", "{}"},
		{"sync/copy", "{}"},
		{"job/status", `{"jobid":99999}`},
		{"job/stop", `{"jobid":99999}`},
	}
	for _, c := range checks {
		res := gomobile.RcloneRPC(c.method, c.input)
		fmt.Printf("STOCK %-20s -> HTTP %d (%s)\n", c.method, res.Status, res.Output)
	}
}
