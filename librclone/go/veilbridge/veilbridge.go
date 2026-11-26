// Package veilbridge exports hardened gomobile bindings for VEIL on Android.
package veilbridge

import (
	"os"
	"runtime/debug"
	"strings"
	"sync"

	"github.com/rclone/rclone/fs/config"
	"github.com/rclone/rclone/fs/config/obscure"
	"github.com/rclone/rclone/fs/rc"
	"github.com/rclone/rclone/librclone/librclone"

	_ "github.com/rclone/rclone/backend/all"
	_ "github.com/rclone/rclone/fs/operations"
	_ "github.com/rclone/rclone/fs/sync"
	_ "github.com/rclone/rclone/lib/plugin"

	_ "golang.org/x/mobile/event/key"
)

var initOnce sync.Once

// VeilConfigureEnvironment sets Android-safe paths, Go heap soft limit, and log verbosity
// before calling RcloneInitialize. Returns empty string on success or an error description.
func VeilConfigureEnvironment(configPath string, cacheDir string, tempDir string, logLevel string, memLimitMiB int64) string {
	if memLimitMiB > 0 {
		debug.SetMemoryLimit(memLimitMiB * 1024 * 1024)
	}
	if cacheDir != "" {
		_ = os.Setenv("RCLONE_CACHE_DIR", cacheDir)
	}
	if tempDir != "" {
		_ = os.Setenv("RCLONE_TEMP_DIR", tempDir)
	}
	level := strings.TrimSpace(strings.ToUpper(logLevel))
	if level == "" {
		level = "NOTICE"
	}
	_ = os.Setenv("RCLONE_LOG_LEVEL", level)
	if configPath != "" {
		if err := config.SetConfigPath(configPath); err != nil {
			return err.Error()
		}
	}
	return ""
}

// VeilSetConfigPassword supplies the rclone.conf encryption passphrase in process memory.
func VeilSetConfigPassword(password string) {
	if password == "" {
		_ = os.Unsetenv("RCLONE_CONFIG_PASS")
	} else {
		_ = os.Setenv("RCLONE_CONFIG_PASS", password)
	}
}

// VeilObscure wraps rclone's password obscurer for config fields.
func VeilObscure(plain string) string {
	out, err := obscure.Obscure(plain)
	if err != nil {
		return ""
	}
	return out
}

// VeilRegisteredMethodsCount returns the number of registered RC endpoints for diagnostics.
func VeilRegisteredMethodsCount() int {
	return len(rc.Calls.List())
}

// RcloneInitialize initializes rclone as a library once per process.
func RcloneInitialize() {
	initOnce.Do(func() {
		librclone.Initialize()
	})
}

// RcloneFinalize runs Go runtime GC cleanup; active async jobs must be stopped via job/stop first.
func RcloneFinalize() {
	librclone.Finalize()
}

// RcloneRPCResult is returned from RcloneRPC.
type RcloneRPCResult struct {
	Output string
	Status int
}

// RcloneRPC executes a single rclone Remote Control JSON transaction.
func RcloneRPC(method string, input string) *RcloneRPCResult {
	output, status := librclone.RPC(method, input)
	return &RcloneRPCResult{
		Output: output,
		Status: status,
	}
}
