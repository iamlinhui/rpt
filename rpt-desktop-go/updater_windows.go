//go:build windows

package main

import (
	"os"
	"os/exec"
	"path/filepath"
	"strings"
)

func isInnoInstalled() bool {
	exe, err := os.Executable()
	if err != nil {
		return false
	}
	uninsPath := filepath.Join(filepath.Dir(exe), "unins000.exe")
	_, err = os.Stat(uninsPath)
	return err == nil
}

func (a *App) installDownloadedUpdate(filePath string) (bool, string, error) {
	a.Stop()

	lower := strings.ToLower(filepath.Base(filePath))
	if strings.Contains(lower, "setup") {
		var args []string
		if isInnoInstalled() {
			args = []string{"/SILENT", "/SP-", "/CLOSEAPPLICATIONS"}
		} else {
			args = []string{"/CLOSEAPPLICATIONS"}
		}
		cmd := exec.Command(filePath, args...)
		if err := cmd.Start(); err != nil {
			return false, "", err
		}
		return true, "安装程序已启动，应用即将退出并自动完成更新", nil
	}

	cmd := exec.Command("explorer.exe", "/select,", filePath)
	if err := cmd.Start(); err != nil {
		return false, "", err
	}
	return false, "新版本已下载，已在资源管理器中定位文件", nil
}
