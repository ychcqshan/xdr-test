package main

import (
	"archive/zip"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net/http"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"syscall"
	"time"
)

// UpgradePackageInfo 是服务端下发的升级包元数据（对应 Java UpgradePackage）
type UpgradePackageInfo struct {
	ID           string `json:"id"`
	Version      string `json:"version"`
	Platform     string `json:"platform"`
	Arch         string `json:"arch"`
	FileName     string `json:"fileName"`
	FileSize     int64  `json:"fileSize"`
	Checksum     string `json:"checksum"`
	ReleaseNotes string `json:"releaseNotes"`
	DownloadURL  string `json:"downloadUrl"`
}

// UpgradeTaskInfo 是待办升级任务（含包元数据）
type UpgradeTaskInfo struct {
	ID        string              `json:"id"`
	PackageID string              `json:"packageId"`
	Status    string              `json:"status"`
	Progress  int                 `json:"progress"`
	Package   *UpgradePackageInfo `json:"package"`
}

// GetPendingUpgrade 拉取当前 Agent 的待办升级任务；无任务返回 nil
func (c *Comm) GetPendingUpgrade(ctx context.Context) (*UpgradeTaskInfo, error) {
	agentID := c.GetAgentID()
	if agentID == "" {
		return nil, nil
	}
	endpoint := fmt.Sprintf("/api/v1/upgrades/tasks/pending/%s", url.PathEscape(agentID))
	status, data, err := c.request(ctx, http.MethodGet, endpoint, nil, nil)
	if err != nil {
		return nil, err
	}
	if status == http.StatusForbidden || status == http.StatusNotFound {
		return nil, nil
	}
	if status >= 400 {
		return nil, fmt.Errorf("HTTP %d: %s", status, truncate(string(data), 200))
	}
	var env struct {
		Code int             `json:"code"`
		Data json.RawMessage `json:"data"`
	}
	if err := json.Unmarshal(data, &env); err != nil {
		return nil, err
	}
	if env.Code != 200 || len(env.Data) == 0 || string(env.Data) == "null" {
		return nil, nil
	}
	var task UpgradeTaskInfo
	if err := json.Unmarshal(env.Data, &task); err != nil {
		return nil, err
	}
	if task.ID == "" {
		return nil, nil
	}
	return &task, nil
}

// ReportUpgradeStatus 回传升级任务状态（身份由网关注入的 X-Agent-Id 决定）
func (c *Comm) ReportUpgradeStatus(ctx context.Context, status string, progress int, errMsg string) error {
	q := url.Values{}
	q.Set("status", status)
	if progress >= 0 {
		q.Set("progress", fmt.Sprintf("%d", progress))
	}
	if errMsg != "" {
		q.Set("error", truncate(errMsg, 500))
	}
	st, data, err := c.request(ctx, http.MethodPost, "/api/v1/upgrades/tasks/status", q, nil)
	if err != nil {
		return err
	}
	if st >= 400 {
		return fmt.Errorf("HTTP %d: %s", st, truncate(string(data), 200))
	}
	return nil
}

// DownloadUpgradePackage 流式下载升级包（独立 10 分钟超时，401 自动重注册重试一次）
func (c *Comm) DownloadUpgradePackage(ctx context.Context, endpoint, dest string) error {
	dlCtx, cancel := context.WithTimeout(ctx, 10*time.Minute)
	defer cancel()
	client := &http.Client{Transport: c.http.Transport}
	do := func() (*http.Response, error) {
		req, err := http.NewRequestWithContext(dlCtx, http.MethodGet, c.cfg.ServerURL+endpoint, nil)
		if err != nil {
			return nil, err
		}
		c.mu.RLock()
		token := c.token
		c.mu.RUnlock()
		if token != "" {
			req.Header.Set("Authorization", "Bearer "+token)
		}
		return client.Do(req)
	}
	resp, err := do()
	if err != nil {
		return err
	}
	if resp.StatusCode == http.StatusUnauthorized {
		resp.Body.Close()
		if !c.tryRegister(ctx) {
			return errors.New("下载返回 401 且重新注册失败")
		}
		resp, err = do()
		if err != nil {
			return err
		}
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		b, _ := io.ReadAll(io.LimitReader(resp.Body, 512))
		return fmt.Errorf("HTTP %d: %s", resp.StatusCode, strings.TrimSpace(string(b)))
	}
	f, err := os.OpenFile(dest, os.O_CREATE|os.O_TRUNC|os.O_WRONLY, 0600)
	if err != nil {
		return err
	}
	_, copyErr := io.Copy(f, resp.Body)
	closeErr := f.Close()
	if copyErr != nil {
		_ = os.Remove(dest)
		return copyErr
	}
	return closeErr
}

// UpgradeManager 负责 Linux/麒麟 Go 探针的远程自升级
type UpgradeManager struct {
	cfg       Config
	comm      *Comm
	logger    *log.Logger
	updateDir string
	statePath string
}

type upgradeState struct {
	TaskID        string `json:"taskId"`
	TargetVersion string `json:"targetVersion"`
	FromVersion   string `json:"fromVersion"`
	TargetPath    string `json:"targetPath"`
	BackupPath    string `json:"backupPath"`
	DownloadPath  string `json:"downloadPath"`
	StartedAt     string `json:"startedAt"`
}

func newUpgradeManager(cfg Config, comm *Comm, logger *log.Logger) *UpgradeManager {
	dir := filepath.Join(cfg.BaseDir, "update")
	return &UpgradeManager{
		cfg:       cfg,
		comm:      comm,
		logger:    logger,
		updateDir: dir,
		statePath: filepath.Join(dir, "state.json"),
	}
}

func (m *UpgradeManager) readState() *upgradeState {
	b, err := os.ReadFile(m.statePath)
	if err != nil {
		return nil
	}
	var st upgradeState
	if err := json.Unmarshal(b, &st); err != nil || st.TargetVersion == "" {
		return nil
	}
	return &st
}

func (m *UpgradeManager) writeState(st *upgradeState) error {
	if err := os.MkdirAll(m.updateDir, 0755); err != nil {
		return err
	}
	b, err := json.MarshalIndent(st, "", "  ")
	if err != nil {
		return err
	}
	tmp := m.statePath + ".tmp"
	if err := os.WriteFile(tmp, b, 0600); err != nil {
		return err
	}
	return os.Rename(tmp, m.statePath)
}

func (m *UpgradeManager) clearState() {
	_ = os.Remove(m.statePath)
}

func (m *UpgradeManager) finishState(ctx context.Context, st *upgradeState, status, message string) {
	progress := -1
	if status == "SUCCESS" {
		progress = 100
	}
	if err := m.comm.ReportUpgradeStatus(ctx, status, progress, message); err != nil {
		m.logger.Printf("升级终态 %s 回传失败（稍后重试）: %v", status, err)
		return
	}
	if status == "SUCCESS" {
		m.logger.Printf("远程升级成功: %s -> %s", st.FromVersion, st.TargetVersion)
		for _, p := range []string{st.DownloadPath, st.TargetPath + ".new"} {
			if p != "" {
				_ = os.Remove(p)
			}
		}
	} else {
		m.logger.Printf("远程升级失败: %s", message)
	}
	m.clearState()
}

// ConfirmAfterHeartbeat 心跳成功后确认升级结果
func (m *UpgradeManager) ConfirmAfterHeartbeat(ctx context.Context) {
	st := m.readState()
	if st == nil {
		return
	}
	if st.TargetVersion == AgentVersion {
		m.finishState(ctx, st, "SUCCESS", "")
	}
}

// Poll 周期任务：处理遗留状态或拉取新升级任务
func (m *UpgradeManager) Poll(ctx context.Context) {
	if !m.cfg.UpgradeEnabled {
		return
	}
	if st := m.readState(); st != nil {
		if st.TargetVersion == AgentVersion {
			m.finishState(ctx, st, "SUCCESS", "")
		} else {
			m.finishState(ctx, st, "FAILED",
				fmt.Sprintf("升级后版本仍为 %s（目标 %s），已回滚或替换未生效", AgentVersion, st.TargetVersion))
		}
		return
	}
	task, err := m.comm.GetPendingUpgrade(ctx)
	if err != nil {
		m.logger.Printf("拉取升级任务失败: %v", err)
		return
	}
	if task == nil {
		return
	}
	m.execute(ctx, task)
}

func (m *UpgradeManager) fail(ctx context.Context, msg string) {
	m.logger.Printf("升级失败: %s", msg)
	if err := m.comm.ReportUpgradeStatus(ctx, "FAILED", -1, msg); err != nil {
		m.logger.Printf("回传升级失败状态异常: %v", err)
	}
}

func (m *UpgradeManager) report(ctx context.Context, status string, progress int) {
	if err := m.comm.ReportUpgradeStatus(ctx, status, progress, ""); err != nil {
		m.logger.Printf("回传升级状态 %s 失败: %v", status, err)
	}
}

func (m *UpgradeManager) compatible(platform, arch string) (bool, string) {
	info := getOSInfo()
	p := strings.ToLower(strings.TrimSpace(platform))
	allowed := map[string]bool{"": true, "all": true, "any": true, "linux": true, strings.ToLower(info.OsType): true}
	if !allowed[p] {
		return false, fmt.Sprintf("升级包平台为 %s，当前终端为 %s(%s)", platform, info.OsType, info.DistroID)
	}
	a := strings.ToLower(strings.TrimSpace(arch))
	if a != "" && a != "*" && a != "all" && a != "any" && a != strings.ToLower(info.Arch) && a != strings.ToLower(runtime.GOARCH) {
		return false, fmt.Sprintf("升级包架构为 %s，当前终端为 %s", arch, info.Arch)
	}
	return true, ""
}

// resolveExecutable 返回当前运行二进制的真实路径（解析符号链接）
func resolveExecutable() (string, error) {
	exe, err := os.Executable()
	if err != nil {
		return "", err
	}
	if real, err := filepath.EvalSymlinks(exe); err == nil {
		exe = real
	}
	return exe, nil
}

func (m *UpgradeManager) execute(ctx context.Context, task *UpgradeTaskInfo) {
	pkg := task.Package
	if pkg == nil {
		m.fail(ctx, "升级任务缺少升级包信息（升级包可能已被删除）")
		return
	}
	expected := strings.TrimPrefix(strings.TrimSpace(pkg.Version), "v")
	if expected == "" {
		m.fail(ctx, "升级包缺少版本号")
		return
	}
	if ok, reason := m.compatible(pkg.Platform, pkg.Arch); !ok {
		m.fail(ctx, "升级包与当前终端不匹配，拒绝安装: "+reason)
		return
	}
	checksum := strings.ToLower(strings.TrimSpace(pkg.Checksum))
	if len(checksum) != 64 {
		m.fail(ctx, "升级包缺少有效的 SHA-256 校验值，拒绝安装")
		return
	}
	exePath, err := resolveExecutable()
	if err != nil {
		m.fail(ctx, fmt.Sprintf("无法定位当前探针路径: %v", err))
		return
	}
	if err := os.MkdirAll(m.updateDir, 0755); err != nil {
		m.fail(ctx, fmt.Sprintf("创建升级目录失败: %v", err))
		return
	}

	filename := filepath.Base(strings.TrimSpace(pkg.FileName))
	if filename == "" || filename == "." || filename == "/" {
		filename = fmt.Sprintf("upgrade-%s.bin", expected)
	}
	downloadPath := filepath.Join(m.updateDir, filename)
	downloadURL := pkg.DownloadURL
	if downloadURL == "" {
		downloadURL = fmt.Sprintf("/api/v1/upgrades/packages/%s/download", url.PathEscape(pkg.ID))
	}

	m.logger.Printf("发现升级任务: 版本 %s 文件 %s 平台 %s/%s", expected, filename, pkg.Platform, pkg.Arch)
	m.report(ctx, "DOWNLOADING", 5)
	if err := m.comm.DownloadUpgradePackage(ctx, downloadURL, downloadPath); err != nil {
		_ = os.Remove(downloadPath)
		m.fail(ctx, "升级包下载失败: "+err.Error())
		return
	}
	if pkg.FileSize > 0 {
		if fi, err := os.Stat(downloadPath); err != nil || fi.Size() != pkg.FileSize {
			_ = os.Remove(downloadPath)
			got := int64(-1)
			if fi != nil {
				got = fi.Size()
			}
			m.fail(ctx, fmt.Sprintf("升级包大小不一致: 期望 %d 实际 %d", pkg.FileSize, got))
			return
		}
	}
	actual, err := fileSHA256(downloadPath)
	if err != nil {
		_ = os.Remove(downloadPath)
		m.fail(ctx, "读取升级包失败: "+err.Error())
		return
	}
	if actual != checksum {
		_ = os.Remove(downloadPath)
		m.fail(ctx, fmt.Sprintf("SHA-256 校验失败，已丢弃升级包（期望 %.12s… 实际 %.12s…）", checksum, actual))
		return
	}
	m.logger.Printf("升级包校验通过: %s sha256=%.16s…", filename, actual)
	m.report(ctx, "DOWNLOADING", 50)

	// 新二进制必须落在与当前 exe 同一文件系统，保证 rename 原子性
	newPath := exePath + ".new"
	if err := extractExecutable(downloadPath, filename, newPath); err != nil {
		_ = os.Remove(downloadPath)
		_ = os.Remove(newPath)
		m.fail(ctx, "升级包解包失败: "+err.Error())
		return
	}
	if err := os.Chmod(newPath, 0755); err != nil {
		_ = os.Remove(newPath)
		m.fail(ctx, "设置新版本执行权限失败: "+err.Error())
		return
	}
	if err := probeNewBinary(newPath, expected); err != nil {
		_ = os.Remove(newPath)
		m.fail(ctx, "新版本预检失败: "+err.Error())
		return
	}
	m.logger.Printf("新版本预检通过: %s", expected)
	m.report(ctx, "INSTALLING", 80)

	backupPath := exePath + ".bak"
	if err := copyFile(exePath, backupPath, 0755); err != nil {
		_ = os.Remove(newPath)
		m.fail(ctx, "备份当前版本失败: "+err.Error())
		return
	}
	st := &upgradeState{
		TaskID:        task.ID,
		TargetVersion: expected,
		FromVersion:   AgentVersion,
		TargetPath:    exePath,
		BackupPath:    backupPath,
		DownloadPath:  downloadPath,
		StartedAt:     isoTime(time.Now()),
	}
	if err := m.writeState(st); err != nil {
		_ = os.Remove(newPath)
		m.fail(ctx, "写入升级状态失败: "+err.Error())
		return
	}
	if err := os.Rename(newPath, exePath); err != nil {
		m.clearState()
		_ = os.Remove(newPath)
		m.fail(ctx, "替换二进制失败: "+err.Error())
		return
	}
	m.logger.Printf("二进制已替换，exec 重启新版本: %s -> %s", AgentVersion, expected)
	// 原地 exec 新二进制（PID 不变，sd_notify/systemd 归属不变；agent.lock FD 为 CLOEXEC，新进程会重新加锁）
	if err := syscall.Exec(exePath, os.Args, os.Environ()); err != nil {
		m.logger.Printf("exec 新版本失败，回滚旧版本: %v", err)
		if rbErr := restoreBackup(exePath, backupPath); rbErr != nil {
			m.logger.Printf("回滚失败: %v", rbErr)
		}
		m.clearState()
		m.fail(ctx, "重启新版本失败，已回滚: "+err.Error())
		return
	}
}

func fileSHA256(path string) (string, error) {
	f, err := os.Open(path)
	if err != nil {
		return "", err
	}
	defer f.Close()
	h := sha256.New()
	if _, err := io.Copy(h, f); err != nil {
		return "", err
	}
	return hex.EncodeToString(h.Sum(nil)), nil
}

func copyFile(src, dst string, mode os.FileMode) error {
	in, err := os.Open(src)
	if err != nil {
		return err
	}
	defer in.Close()
	out, err := os.OpenFile(dst, os.O_CREATE|os.O_TRUNC|os.O_WRONLY, mode)
	if err != nil {
		return err
	}
	_, copyErr := io.Copy(out, in)
	closeErr := out.Close()
	if copyErr != nil {
		return copyErr
	}
	if closeErr != nil {
		return closeErr
	}
	return os.Chmod(dst, mode)
}

func restoreBackup(exePath, backupPath string) error {
	tmp := exePath + ".rollback"
	if err := copyFile(backupPath, tmp, 0755); err != nil {
		return err
	}
	return os.Rename(tmp, exePath)
}

func probeNewBinary(path, expected string) error {
	pctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()
	out, err := exec.CommandContext(pctx, path, "--version").CombinedOutput()
	text := strings.TrimSpace(string(out))
	if err != nil {
		return fmt.Errorf("新版本 --version 预检失败: %v（输出: %.120s）", err, text)
	}
	if expected != "" && !strings.Contains(text, expected) {
		return fmt.Errorf("升级包版本不匹配: 期望 %s，新程序输出 %.120s", expected, text)
	}
	return nil
}

func extractExecutable(archivePath, filename, dest string) error {
	lower := strings.ToLower(filename)
	if lower == "" || (!strings.HasSuffix(lower, ".bin") && !strings.HasSuffix(lower, ".zip") && !strings.HasSuffix(lower, ".tar") && !strings.HasSuffix(lower, ".gz")) {
		// 未带扩展名也按内容嗅探
	}
	zr, zipErr := zip.OpenReader(archivePath)
	if zipErr == nil {
		defer zr.Close()
		entry := selectZipEntry(&zr.Reader)
		if entry == nil {
			return errors.New("压缩包内未找到适用于当前架构的探针二进制")
		}
		src, err := entry.Open()
		if err != nil {
			return err
		}
		defer src.Close()
		out, err := os.OpenFile(dest, os.O_CREATE|os.O_TRUNC|os.O_WRONLY, 0755)
		if err != nil {
			return err
		}
		_, err = io.Copy(out, src)
		closeErr := out.Close()
		if err != nil {
			return err
		}
		return closeErr
	}
	// 非 zip：视为单个二进制文件直接复制
	info, err := os.Stat(archivePath)
	if err != nil {
		return err
	}
	if info.IsDir() {
		return errors.New("升级包不是有效文件")
	}
	return copyFile(archivePath, dest, 0755)
}

// selectZipEntry 在分发包中按当前架构挑选探针二进制，跳过脚本/说明等文本文件
func selectZipEntry(zr *zip.Reader) *zip.File {
	goarch := runtime.GOARCH
	norm := normalizeArch(goarch)
	otherArchTokens := map[string]bool{"amd64": true, "arm64": true, "loong64": true, "x86_64": true, "aarch64": true, "loongarch64": true}
	delete(otherArchTokens, goarch)
	delete(otherArchTokens, norm)

	var best *zip.File
	bestScore := -1
	for _, f := range zr.File {
		if f.FileInfo().IsDir() {
			continue
		}
		base := strings.ToLower(filepath.Base(f.Name))
		if base == "" || strings.HasPrefix(base, ".") {
			continue
		}
		ext := filepath.Ext(base)
		switch ext {
		case ".sh", ".service", ".md", ".yaml", ".yml", ".txt", ".json", ".conf", ".sig":
			continue
		}
		score := 0
		if strings.Contains(base, goarch) || strings.Contains(base, norm) {
			score += 10
		}
		other := false
		for tok := range otherArchTokens {
			if strings.Contains(base, tok) {
				other = true
				break
			}
		}
		if other {
			continue
		}
		if strings.Contains(base, "xdr-agent") {
			score += 5
		}
		if ext == "" || ext == ".bin" {
			score += 1
		}
		if score > bestScore {
			bestScore = score
			best = f
		}
	}
	return best
}
