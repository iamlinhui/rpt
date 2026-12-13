//go:build linux

package main

import (
	"io"
	"os"
	"os/exec"
	"path/filepath"
)

func (a *App) installDownloadedUpdate(filePath string) (bool, string, error) {
	if err := os.Chmod(filePath, 0755); err != nil {
		return false, "", err
	}

	exePath, err := os.Executable()
	if err == nil {
		if resolved, rerr := filepath.EvalSymlinks(exePath); rerr == nil {
			exePath = resolved
		}
		if replaceErr := replaceExecutable(exePath, filePath); replaceErr == nil {
			a.Stop()
			cmd := exec.Command(exePath)
			cmd.Dir = filepath.Dir(exePath)
			if startErr := cmd.Start(); startErr == nil {
				return true, "更新完成，正在重启应用...", nil
			}
			return false, "更新已完成，请手动重新启动应用", nil
		}
	}

	_ = exec.Command("xdg-open", filepath.Dir(filePath)).Start()
	return false, "新版本已下载至 " + filePath + "，请手动替换", nil
}

func replaceExecutable(exePath, newFile string) error {
	stagePath := exePath + ".new"
	src, err := os.Open(newFile)
	if err != nil {
		return err
	}
	dst, err := os.OpenFile(stagePath, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, 0755)
	if err != nil {
		_ = src.Close()
		return err
	}
	_, copyErr := io.Copy(dst, src)
	closeSrcErr := src.Close()
	closeDstErr := dst.Close()
	if copyErr != nil {
		_ = os.Remove(stagePath)
		return copyErr
	}
	if closeSrcErr != nil {
		_ = os.Remove(stagePath)
		return closeSrcErr
	}
	if closeDstErr != nil {
		_ = os.Remove(stagePath)
		return closeDstErr
	}
	if err := os.Chmod(stagePath, 0755); err != nil {
		_ = os.Remove(stagePath)
		return err
	}
	if err := os.Rename(stagePath, exePath); err != nil {
		_ = os.Remove(stagePath)
		return err
	}
	return nil
}
