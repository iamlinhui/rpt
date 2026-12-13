//go:build darwin

package main

import "os/exec"

func (a *App) installDownloadedUpdate(filePath string) (bool, string, error) {
	if err := exec.Command("open", filePath).Start(); err != nil {
		return false, "", err
	}
	return false, "安装包已下载并打开，请将应用拖入 Applications 完成更新", nil
}
