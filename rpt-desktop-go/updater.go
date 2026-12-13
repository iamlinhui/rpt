package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"time"

	wr "github.com/wailsapp/wails/v2/pkg/runtime"
)

var (
	updateAPIEndpoint          = "https://api.github.com/repos/iamlinhui/rpt/releases/latest"
	releasesPageURL            = "https://github.com/iamlinhui/rpt/releases"
	updateHTTPTransport        http.RoundTripper
	allowAnyDownloadURLForTest bool
)

// UpdateInfo describes the result of checking GitHub Releases for a newer version.
type UpdateInfo struct {
	HasUpdate      bool   `json:"hasUpdate"`
	CurrentVersion string `json:"currentVersion"`
	LatestVersion  string `json:"latestVersion"`
	ReleaseNotes   string `json:"releaseNotes"`
	ReleaseURL     string `json:"releaseUrl"`
	PublishedAt    string `json:"publishedAt"`
	AssetName      string `json:"assetName"`
	AssetURL       string `json:"assetUrl"`
	AssetSize      int64  `json:"assetSize"`
	CanAutoInstall bool   `json:"canAutoInstall"`
	Error          string `json:"error"`
}

// UpdateProgress reports download and installation progress to the frontend.
type UpdateProgress struct {
	Stage      string `json:"stage"` // downloading, installing, done, error, canceled
	Downloaded int64  `json:"downloaded"`
	Total      int64  `json:"total"`
	Percent    int    `json:"percent"`
	Message    string `json:"message"`
}

type githubRelease struct {
	TagName     string        `json:"tag_name"`
	Name        string        `json:"name"`
	Body        string        `json:"body"`
	HTMLURL     string        `json:"html_url"`
	PublishedAt string        `json:"published_at"`
	Assets      []githubAsset `json:"assets"`
}

type githubAsset struct {
	Name               string `json:"name"`
	BrowserDownloadURL string `json:"browser_download_url"`
	Size               int64  `json:"size"`
}

func newUpdateHTTPClient(timeout time.Duration) *http.Client {
	transport := updateHTTPTransport
	if transport == nil {
		if dt, ok := http.DefaultTransport.(*http.Transport); ok {
			cloned := dt.Clone()
			cloned.ResponseHeaderTimeout = 30 * time.Second
			transport = cloned
		} else {
			transport = http.DefaultTransport
		}
	}
	return &http.Client{
		Timeout:   timeout,
		Transport: transport,
	}
}

// CheckUpdate queries the latest GitHub Release and compares it with appVersion.
func (a *App) CheckUpdate() *UpdateInfo {
	info := &UpdateInfo{
		CurrentVersion: appVersion,
		ReleaseURL:     releasesPageURL,
	}

	req, err := http.NewRequest(http.MethodGet, updateAPIEndpoint, nil)
	if err != nil {
		info.Error = fmt.Sprintf("创建更新请求失败: %v", err)
		return info
	}
	req.Header.Set("User-Agent", "rpt-desktop/"+appVersion)
	req.Header.Set("Accept", "application/vnd.github+json")

	resp, err := newUpdateHTTPClient(15 * time.Second).Do(req)
	if err != nil {
		info.Error = fmt.Sprintf("检查更新失败: %v", err)
		return info
	}
	defer resp.Body.Close()

	if resp.StatusCode != http.StatusOK {
		info.Error = fmt.Sprintf("检查更新失败: HTTP %d", resp.StatusCode)
		return info
	}

	var rel githubRelease
	if err := json.NewDecoder(io.LimitReader(resp.Body, 2*1024*1024)).Decode(&rel); err != nil {
		info.Error = fmt.Sprintf("解析更新信息失败: %v", err)
		return info
	}

	latest := strings.TrimSpace(rel.TagName)
	if latest == "" {
		latest = strings.TrimSpace(rel.Name)
	}
	latest = strings.TrimPrefix(strings.TrimPrefix(latest, "v"), "V")

	info.LatestVersion = latest
	info.ReleaseNotes = rel.Body
	info.PublishedAt = rel.PublishedAt
	if rel.HTMLURL != "" {
		info.ReleaseURL = rel.HTMLURL
	}
	if latest == "" {
		info.Error = "未获取到有效版本号"
		return info
	}

	info.HasUpdate = compareVersions(latest, appVersion) > 0
	if asset := selectReleaseAsset(rel.Assets, runtime.GOOS, runtime.GOARCH); asset != nil {
		info.AssetName = asset.Name
		info.AssetURL = asset.BrowserDownloadURL
		info.AssetSize = asset.Size
		info.CanAutoInstall = true
	}
	return info
}

// DownloadAndInstallUpdate downloads the selected release asset and triggers OS-appropriate installation.
func (a *App) DownloadAndInstallUpdate(assetURL, assetName string, expectedSize int64) string {
	if err := validateDownloadURL(assetURL); err != nil {
		msg := err.Error()
		a.emitUpdateProgress(UpdateProgress{Stage: "error", Message: msg})
		return msg
	}
	cleanName, err := sanitizeAssetName(assetName)
	if err != nil {
		msg := err.Error()
		a.emitUpdateProgress(UpdateProgress{Stage: "error", Message: msg})
		return msg
	}

	a.updateMu.Lock()
	if a.updating {
		a.updateMu.Unlock()
		return "正在更新中，请勿重复操作"
	}
	ctx, cancel := context.WithCancel(context.Background())
	a.updating = true
	a.updateCancel = cancel
	a.updateMu.Unlock()

	defer func() {
		cancel()
		a.updateMu.Lock()
		a.updating = false
		a.updateCancel = nil
		a.updateMu.Unlock()
	}()

	downloadDir := filepath.Join(os.TempDir(), "rpt-update")
	if err := os.MkdirAll(downloadDir, 0755); err != nil {
		msg := fmt.Sprintf("创建临时目录失败: %v", err)
		a.emitUpdateProgress(UpdateProgress{Stage: "error", Message: msg})
		return msg
	}
	destPath := filepath.Join(downloadDir, cleanName)

	a.emitUpdateProgress(UpdateProgress{
		Stage:   "downloading",
		Total:   expectedSize,
		Message: "正在连接下载服务器...",
	})

	client := newUpdateHTTPClient(0)
	var lastEmit time.Time
	err = downloadFile(ctx, client, assetURL, destPath, expectedSize, func(downloaded, total int64) {
		now := time.Now()
		if now.Sub(lastEmit) < 100*time.Millisecond && (total <= 0 || downloaded < total) {
			return
		}
		lastEmit = now
		pct := 0
		if total > 0 {
			pct = int(downloaded * 100 / total)
			if pct > 100 {
				pct = 100
			}
		}
		a.emitUpdateProgress(UpdateProgress{
			Stage:      "downloading",
			Downloaded: downloaded,
			Total:      total,
			Percent:    pct,
			Message:    "正在下载更新包...",
		})
	})
	if err != nil {
		if errors.Is(err, context.Canceled) {
			a.emitUpdateProgress(UpdateProgress{Stage: "canceled", Message: "已取消更新"})
			return "已取消更新"
		}
		msg := fmt.Sprintf("下载更新失败: %v", err)
		a.emitUpdateProgress(UpdateProgress{Stage: "error", Message: msg})
		return msg
	}

	shouldQuit, doneMsg, err := a.installDownloadedUpdate(destPath)
	if err != nil {
		msg := fmt.Sprintf("安装更新失败: %v", err)
		a.emitUpdateProgress(UpdateProgress{Stage: "error", Message: msg})
		return msg
	}

	if shouldQuit {
		a.emitUpdateProgress(UpdateProgress{
			Stage:      "installing",
			Downloaded: expectedSize,
			Total:      expectedSize,
			Percent:    100,
			Message:    doneMsg,
		})
		a.mu.Lock()
		a.quitting = true
		a.mu.Unlock()
		go func() {
			time.Sleep(300 * time.Millisecond)
			if a.ctx != nil {
				wr.Quit(a.ctx)
			}
		}()
		return ""
	}

	a.emitUpdateProgress(UpdateProgress{
		Stage:      "done",
		Downloaded: expectedSize,
		Total:      expectedSize,
		Percent:    100,
		Message:    doneMsg,
	})
	return ""
}

// CancelUpdate cancels an in-progress update download if one is running.
func (a *App) CancelUpdate() {
	a.updateMu.Lock()
	cancel := a.updateCancel
	a.updateMu.Unlock()
	if cancel != nil {
		cancel()
	}
}

func (a *App) emitUpdateProgress(p UpdateProgress) {
	if a.ctx != nil {
		wr.EventsEmit(a.ctx, "update:progress", p)
	}
}

func sanitizeAssetName(name string) (string, error) {
	trimmed := strings.TrimSpace(name)
	if trimmed == "" || strings.ContainsAny(trimmed, "/\\") {
		return "", fmt.Errorf("无效的安装包文件名")
	}
	base := filepath.Base(trimmed)
	if base == "" || base == "." || base == ".." || base != trimmed {
		return "", fmt.Errorf("无效的安装包文件名")
	}
	return base, nil
}

func validateDownloadURL(rawURL string) error {
	u, err := url.Parse(strings.TrimSpace(rawURL))
	if err != nil || u.Hostname() == "" {
		return fmt.Errorf("无效的下载地址")
	}
	scheme := strings.ToLower(u.Scheme)
	if allowAnyDownloadURLForTest {
		if scheme != "http" && scheme != "https" {
			return fmt.Errorf("不支持的下载地址协议")
		}
		return nil
	}
	if scheme != "https" {
		return fmt.Errorf("仅支持 HTTPS 下载地址")
	}
	host := strings.ToLower(u.Hostname())
	if host != "github.com" && !strings.HasSuffix(host, ".githubusercontent.com") {
		return fmt.Errorf("不受信任的更新下载地址: %s", host)
	}
	return nil
}

func downloadFile(ctx context.Context, client *http.Client, assetURL, destPath string, expectedSize int64, onProgress func(downloaded, total int64)) error {
	partPath := destPath + ".part"
	_ = os.Remove(partPath)

	req, err := http.NewRequestWithContext(ctx, http.MethodGet, assetURL, nil)
	if err != nil {
		return err
	}
	req.Header.Set("User-Agent", "rpt-desktop/"+appVersion)

	resp, err := client.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()

	if resp.StatusCode != http.StatusOK {
		return fmt.Errorf("HTTP %d", resp.StatusCode)
	}

	total := expectedSize
	if resp.ContentLength > 0 {
		total = resp.ContentLength
	}

	f, err := os.OpenFile(partPath, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, 0644)
	if err != nil {
		return err
	}

	cleanup := true
	defer func() {
		if cleanup {
			_ = os.Remove(partPath)
		}
	}()

	buf := make([]byte, 32*1024)
	var downloaded int64
	for {
		if err := ctx.Err(); err != nil {
			_ = f.Close()
			return err
		}
		n, readErr := resp.Body.Read(buf)
		if n > 0 {
			wn, writeErr := f.Write(buf[:n])
			if writeErr != nil {
				_ = f.Close()
				return writeErr
			}
			if wn != n {
				_ = f.Close()
				return io.ErrShortWrite
			}
			downloaded += int64(wn)
			if onProgress != nil {
				onProgress(downloaded, total)
			}
		}
		if readErr != nil {
			if readErr == io.EOF {
				break
			}
			_ = f.Close()
			return readErr
		}
	}

	if err := f.Close(); err != nil {
		return err
	}
	if expectedSize > 0 && downloaded != expectedSize {
		return fmt.Errorf("文件大小校验失败: 期望 %d 字节, 实际 %d 字节", expectedSize, downloaded)
	}
	if onProgress != nil {
		onProgress(downloaded, total)
	}

	_ = os.Remove(destPath)
	if err := os.Rename(partPath, destPath); err != nil {
		return err
	}
	cleanup = false
	return nil
}

func selectReleaseAsset(assets []githubAsset, goos, goarch string) *githubAsset {
	isHTTPS := func(raw string) bool {
		u, err := url.Parse(strings.TrimSpace(raw))
		return err == nil && strings.EqualFold(u.Scheme, "https") && u.Hostname() != ""
	}

	var fallback *githubAsset
	for i := range assets {
		a := &assets[i]
		if !isHTTPS(a.BrowserDownloadURL) {
			continue
		}
		lower := strings.ToLower(a.Name)
		switch goos {
		case "windows":
			if strings.HasSuffix(lower, "-windows-setup.exe") || (strings.Contains(lower, "setup") && strings.HasSuffix(lower, ".exe") && strings.Contains(lower, "windows")) {
				return a
			}
			if fallback == nil && strings.Contains(lower, "rpt-desktop") && strings.Contains(lower, "windows") && strings.HasSuffix(lower, ".exe") {
				fallback = a
			}
		case "darwin":
			if strings.Contains(lower, "macos") && strings.Contains(lower, strings.ToLower(goarch)) && strings.HasSuffix(lower, ".dmg") {
				return a
			}
			if fallback == nil && strings.Contains(lower, "darwin") && strings.Contains(lower, strings.ToLower(goarch)) && strings.HasSuffix(lower, ".dmg") {
				fallback = a
			}
		case "linux":
			if strings.Contains(lower, "rpt-desktop") && strings.HasSuffix(lower, "-linux") {
				return a
			}
		}
	}
	return fallback
}

// compareVersions compares two semver-like version strings (e.g. "2.10.0" > "2.8.3").
// Returns 1 if a > b, -1 if a < b, and 0 if equal.
func compareVersions(a, b string) int {
	coreA, preA := splitVersion(a)
	coreB, preB := splitVersion(b)

	partsA := parseNumericSegments(coreA)
	partsB := parseNumericSegments(coreB)
	maxLen := len(partsA)
	if len(partsB) > maxLen {
		maxLen = len(partsB)
	}
	for i := 0; i < maxLen; i++ {
		var va, vb int
		if i < len(partsA) {
			va = partsA[i]
		}
		if i < len(partsB) {
			vb = partsB[i]
		}
		if va > vb {
			return 1
		}
		if va < vb {
			return -1
		}
	}

	if preA == "" && preB == "" {
		return 0
	}
	if preA == "" {
		return 1
	}
	if preB == "" {
		return -1
	}
	return comparePreRelease(preA, preB)
}

func splitVersion(v string) (core, pre string) {
	v = strings.TrimSpace(v)
	v = strings.TrimPrefix(strings.TrimPrefix(v, "v"), "V")
	if idx := strings.IndexByte(v, '+'); idx >= 0 {
		v = v[:idx]
	}
	if idx := strings.IndexByte(v, '-'); idx >= 0 {
		return v[:idx], v[idx+1:]
	}
	return v, ""
}

func parseNumericSegments(core string) []int {
	if core == "" {
		return nil
	}
	raw := strings.Split(core, ".")
	out := make([]int, len(raw))
	for i, seg := range raw {
		n, err := strconv.Atoi(strings.TrimSpace(seg))
		if err == nil && n >= 0 {
			out[i] = n
		}
	}
	return out
}

func comparePreRelease(a, b string) int {
	pa := strings.Split(a, ".")
	pb := strings.Split(b, ".")
	n := len(pa)
	if len(pb) < n {
		n = len(pb)
	}
	for i := 0; i < n; i++ {
		na, erra := strconv.Atoi(pa[i])
		nb, errb := strconv.Atoi(pb[i])
		switch {
		case erra == nil && errb == nil:
			if na > nb {
				return 1
			}
			if na < nb {
				return -1
			}
		case erra == nil:
			return -1 // numeric identifiers have lower precedence than non-numeric
		case errb == nil:
			return 1
		default:
			if pa[i] > pb[i] {
				return 1
			}
			if pa[i] < pb[i] {
				return -1
			}
		}
	}
	if len(pa) > len(pb) {
		return 1
	}
	if len(pa) < len(pb) {
		return -1
	}
	return 0
}
