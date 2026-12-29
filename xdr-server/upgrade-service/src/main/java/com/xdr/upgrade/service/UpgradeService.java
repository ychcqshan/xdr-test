package com.xdr.upgrade.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.xdr.common.exception.BusinessException;
import com.xdr.upgrade.mapper.UpgradePackageMapper;
import com.xdr.upgrade.mapper.UpgradeTaskMapper;
import com.xdr.upgrade.model.UpgradePackage;
import com.xdr.upgrade.model.UpgradeTask;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

@Slf4j
@Service
@RequiredArgsConstructor
public class UpgradeService {

    private final UpgradePackageMapper packageMapper;
    private final UpgradeTaskMapper taskMapper;

    /** 下载票据有效期（秒）。够慢速网络点开，又不至于长期有效 */
    private static final long TICKET_TTL_SECONDS = 300;

    /**
     * 一次性下载票据：ticket -> (平台, 过期时间)。
     * 单实例部署，进程内保存即可；容器重启后票据失效，前端重新点一次就能拿新的。
     */
    private final Map<String, AgentTicket> agentTickets = new ConcurrentHashMap<>();

    private record AgentTicket(String platform, long expireAt) {
    }

    /** 票据换来的文件描述 */
    public record AgentDownload(Resource resource, String fileName) {
    }

    @Value("${upgrade.upload-path:./upgrades}")
    private String uploadPath;

    /**
     * 探针构建产物目录，容器内用 XDR_AGENT_DIR 覆盖。
     * 服务的工作目录是 xdr-server/upgrade-service，因此要回退两级才到项目根。
     *
     * <p>支持逗号分隔多个目录，按顺序查找第一个命中的。这不是过度设计：
     * Windows 包由 Python 版脚本打进 {@code xdr-agent/dist}，
     * Linux 包由 {@code build_release.py} 打进 {@code xdr-agent-go/dist}，
     * 两个包天然不在同一个目录。只配一个目录时，
     * 下载页必然有一半平台报"探针文件不存在"——
     * 而且报错文案指向的是"请先打包"，会把人往"包没构建"上带，
     * 实际包是好的，只是找错了地方。
     */
    @Value("${upgrade.agent-dir:../../xdr-agent/dist,../../xdr-agent-go/dist}")
    private String agentDir;

    /**
     * 探针下发：读取打包产物直接返回，前端不再依赖 nginx 的静态目录。
     * 文件缺失时给出明确路径提示，避免前端只看到 404。
     *
     * Windows 与 Linux 都下发 zip：只给 exe 的话终端侧还要自己找 config.yaml、
     * 自己配开机自启，部署动作无法标准化；zip 内含配置、自启脚本与说明。
     */
    public Resource loadAgentPackage(String platform) {
        String name = agentFileName(platform);

        // 按配置顺序逐个目录找：找到一个就用，全都没找到再报错，
        // 并把所有找过的路径列出来——排查时"到底找了哪些目录"比"没找到"有用得多。
        List<Path> tried = new ArrayList<>();
        for (String dir : agentDir.split(",")) {
            if (dir == null || dir.isBlank()) {
                continue;
            }
            Path base = Paths.get(dir.trim()).toAbsolutePath().normalize();
            Path file = base.resolve(name);
            if (Files.exists(file)) {
                return new FileSystemResource(file);
            }
            tried.add(file);
        }
        throw new BusinessException("探针文件不存在: " + name
                + "，已在以下位置查找: " + tried
                + "。请先执行 build_release.py 打包，或用 XDR_AGENT_DIR 指定产物目录"
                + "（多个目录用逗号分隔）");
    }

    /**
     * 平台 → 分发包文件名。Win7 是独立产物（Python 3.8 内嵌运行时、不含 scapy），
     * 不能和 Win10 版混用：3.12 的运行时在 Win7 上加载不起来。
     *
     * <p>国产化发行版（kylin / uos / euler / 中标麒麟等）共用同一个 Linux 包：
     * Go 探针是零依赖静态 ELF，按架构分发（amd64/arm64/loong64），
     * 与发行版无关——麒麟 V10、统信 UOS、openEuler 装的是同一个 zip。
     * 因此这里做别名归一，而不是要求运维记住"麒麟必须选 linux"。
     *
     * <p>此前只认 linux/win7/windows，导致：
     * <ul>
     *   <li>升级包上传时前端下拉可选 kylin/uos/euler，</li>
     *   <li>但按任务下发（{@code t.platform()}）走到这里就抛"不支持的平台"，</li>
     *   <li>麒麟用户从接口层面根本拿不到包——下载页只暴露 linux 才没暴露此问题。</li>
     * </ul>
     */
    public String agentFileName(String platform) {
        if (platform == null) {
            throw new BusinessException("不支持的平台: null");
        }
        String p = platform.trim().toLowerCase(Locale.ROOT);
        // 国产化 Linux 发行版 → 统一走 Linux Go 包
        if (p.equals("linux") || p.equals("kylin") || p.equals("uos")
                || p.equals("euler") || p.equals("openeuler")
                || p.equals("uniontech") || p.equals("deepin")
                || p.equals("neokylin") || p.equals("ky")) {
            return "xdr-agent-linux.zip";
        }
        if (p.equals("win7") || p.equals("windows7")) {
            return "xdr-agent-win7.zip";
        }
        if (p.equals("windows") || p.equals("win")) {
            return "xdr-agent-win.zip";
        }
        throw new BusinessException("不支持的平台: " + platform);
    }

    /**
     * 生成一次性下载票据。
     *
     * 前端拿到的 URL 可以直接交给浏览器（a.href / location），走原生下载：
     * 立即出进度条、不占内存、不依赖 JS 把整个包读进 blob，也不用把 JWT 拼进 URL。
     * 鉴权发生在调用本方法时（管理端 JWT），票据本身 5 分钟、一次性。
     */
    public Map<String, Object> createAgentDownloadTicket(String platform) {
        Resource file = loadAgentPackage(platform);

        byte[] raw = new byte[24];
        new SecureRandom().nextBytes(raw);
        String ticket = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);

        long now = System.currentTimeMillis();
        long expireAt = now + TICKET_TTL_SECONDS * 1000;
        agentTickets.put(ticket, new AgentTicket(platform, expireAt));
        // 顺手清理过期票据，避免长期运行后 map 只增不减
        agentTickets.entrySet().removeIf(e -> e.getValue().expireAt() < now);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("url", "/api/v1/upgrades/agent-download/" + ticket);
        body.put("file", agentFileName(platform));
        body.put("expireSeconds", TICKET_TTL_SECONDS);
        try {
            body.put("size", file.contentLength());
        } catch (IOException ignored) {
            // 取不到大小不影响下载
        }
        return body;
    }

    /** 核销票据：一次性，取出即删 */
    public AgentDownload consumeAgentTicket(String ticket) {
        if (!StringUtils.hasText(ticket)) {
            throw new BusinessException("下载链接无效");
        }
        AgentTicket t = agentTickets.remove(ticket);
        if (t == null) {
            throw new BusinessException("下载链接无效或已使用，请重新点击下载");
        }
        if (t.expireAt() < System.currentTimeMillis()) {
            throw new BusinessException("下载链接已过期，请重新点击下载");
        }
        return new AgentDownload(loadAgentPackage(t.platform()), agentFileName(t.platform()));
    }

    public List<UpgradePackage> listPackages() {
        return packageMapper.selectList(null);
    }

    public void savePackage(UpgradePackage pkg) {
        if (pkg.getId() == null) {
            packageMapper.insert(pkg);
        } else {
            packageMapper.updateById(pkg);
        }
    }

    /**
     * 上传升级包：落盘后立即计算 SHA-256，作为后续下载校验的基准。
     */
    public UpgradePackage uploadPackage(MultipartFile file, String version, String platform,
                                        String arch, String releaseNotes) {
        if (file == null || file.isEmpty()) {
            throw new BusinessException("升级包文件为空");
        }
        if (!StringUtils.hasText(version)) {
            throw new BusinessException("版本号不能为空");
        }

        String originalName = StringUtils.hasText(file.getOriginalFilename())
                ? file.getOriginalFilename() : "package.bin";
        // 只取文件名，防止 ../ 路径穿越
        String safeName = Paths.get(originalName).getFileName().toString();

        // 先确定主键：checksum 列非空，必须在 insert 之前算好哈希
        String packageId = UUID.randomUUID().toString().replace("-", "");
        Path dir = Paths.get(uploadPath).toAbsolutePath().normalize().resolve(packageId);
        Path target = dir.resolve(safeName);

        String checksum;
        try {
            Files.createDirectories(dir);
            try (InputStream in = file.getInputStream()) {
                Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
            }
            checksum = sha256(target);
        } catch (IOException e) {
            throw new BusinessException("保存升级包失败: " + e.getMessage());
        }

        UpgradePackage pkg = new UpgradePackage();
        pkg.setId(packageId);
        pkg.setVersion(version.trim());
        pkg.setPlatform(StringUtils.hasText(platform) ? platform : "windows");
        pkg.setArch(StringUtils.hasText(arch) ? arch : "x86_64");
        pkg.setFileName(safeName);
        pkg.setFileSize(file.getSize());
        pkg.setReleaseNotes(releaseNotes);
        pkg.setChecksum(checksum);

        try {
            packageMapper.insert(pkg);
        } catch (Exception e) {
            // 落库失败时清理已写入的文件，避免留下孤儿包
            try {
                Files.deleteIfExists(target);
                Files.deleteIfExists(dir);
            } catch (IOException ignored) {
            }
            throw new BusinessException("保存升级包记录失败: " + e.getMessage());
        }

        log.info("升级包已上传: id={} version={} size={} sha256={}",
                pkg.getId(), pkg.getVersion(), pkg.getFileSize(), pkg.getChecksum());
        return pkg;
    }

    public Resource loadPackageFile(String id) {
        UpgradePackage pkg = requirePackage(id);
        Path path = resolveFile(pkg);
        if (!Files.exists(path)) {
            throw new BusinessException("升级包文件不存在，请重新上传");
        }
        return new FileSystemResource(path);
    }

    /** 重新计算磁盘文件的哈希，与库中记录比对 */
    public Map<String, Object> verifyPackage(String id) {
        UpgradePackage pkg = requirePackage(id);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", pkg.getId());
        result.put("version", pkg.getVersion());
        result.put("expected", pkg.getChecksum());

        Path path = resolveFile(pkg);
        if (!Files.exists(path)) {
            result.put("exists", false);
            result.put("match", false);
            return result;
        }

        String actual = sha256(path);
        result.put("exists", true);
        result.put("actual", actual);
        result.put("match", pkg.getChecksum() != null && pkg.getChecksum().equalsIgnoreCase(actual));
        return result;
    }

    /**
     * 创建升级任务。percent < 100 时按列表顺序取前 N 个 Agent，实现可控灰度。
     * 同一 Agent 对同一包的进行中/已完成任务会被跳过，避免重复下发。
     */
    public Map<String, Object> createTasks(String packageId, List<String> agentIds, Integer percent) {
        UpgradePackage pkg = requirePackage(packageId);

        List<String> targets = new ArrayList<>();
        if (agentIds != null) {
            for (String agentId : agentIds) {
                if (StringUtils.hasText(agentId) && !targets.contains(agentId)) {
                    targets.add(agentId);
                }
            }
        }
        if (targets.isEmpty()) {
            throw new BusinessException("未指定升级目标");
        }

        int pct = percent == null ? 100 : Math.max(1, Math.min(100, percent));
        int applied = targets.size();
        if (pct < 100) {
            applied = Math.max(1, (int) Math.ceil(targets.size() * pct / 100.0));
            targets = targets.subList(0, applied);
        }

        int created = 0;
        int skipped = 0;
        for (String agentId : targets) {
            Long exists = taskMapper.selectCount(new LambdaQueryWrapper<UpgradeTask>()
                    .eq(UpgradeTask::getAgentId, agentId)
                    .eq(UpgradeTask::getPackageId, packageId)
                    .in(UpgradeTask::getStatus, "PENDING", "DOWNLOADING", "INSTALLING", "SUCCESS"));
            if (exists != null && exists > 0) {
                skipped++;
                continue;
            }
            UpgradeTask task = new UpgradeTask();
            task.setAgentId(agentId);
            task.setPackageId(packageId);
            task.setStatus("PENDING");
            task.setProgress(0);
            taskMapper.insert(task);
            created++;
        }

        log.info("升级任务下发: package={} 版本={} 目标={} 灰度={}% 新建={} 跳过={}",
                packageId, pkg.getVersion(), applied, pct, created, skipped);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("packageId", packageId);
        result.put("version", pkg.getVersion());
        result.put("percent", pct);
        result.put("targets", applied);
        result.put("created", created);
        result.put("skipped", skipped);
        return result;
    }

    public UpgradeTask getPendingUpgrade(String agentId) {
        return taskMapper.selectOne(new LambdaQueryWrapper<UpgradeTask>()
                .eq(UpgradeTask::getAgentId, agentId)
                .in(UpgradeTask::getStatus, "PENDING", "DOWNLOADING", "INSTALLING")
                .last("LIMIT 1"));
    }

    /**
     * Agent 拉取待办升级任务：任务 + 升级包元数据（含校验值与下载地址）。
     * 下载走网关透传的接口，Agent 不依赖管理端登录态。
     */
    public Map<String, Object> getPendingUpgradeDetail(String agentId) {
        if (!StringUtils.hasText(agentId)) {
            throw new BusinessException("缺少 agentId");
        }
        UpgradeTask task = getPendingUpgrade(agentId);
        if (task == null) {
            return null;
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", task.getId());
        data.put("agentId", task.getAgentId());
        data.put("packageId", task.getPackageId());
        data.put("status", task.getStatus());
        data.put("progress", task.getProgress());
        data.put("createdAt", task.getCreatedAt());

        UpgradePackage pkg = packageMapper.selectById(task.getPackageId());
        if (pkg != null) {
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("id", pkg.getId());
            p.put("version", pkg.getVersion());
            p.put("platform", pkg.getPlatform());
            p.put("arch", pkg.getArch());
            p.put("fileName", pkg.getFileName());
            p.put("fileSize", pkg.getFileSize());
            p.put("checksum", pkg.getChecksum());
            p.put("releaseNotes", pkg.getReleaseNotes());
            p.put("downloadUrl", "/api/v1/upgrades/packages/" + pkg.getId() + "/download");
            data.put("package", p);
        }
        return data;
    }

    /** 任务列表，供管理端实时流展示 */
    public List<UpgradeTask> listTasks(String status, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        LambdaQueryWrapper<UpgradeTask> query = new LambdaQueryWrapper<>();
        if (StringUtils.hasText(status) && !"ALL".equals(status)) {
            query.eq(UpgradeTask::getStatus, status);
        }
        query.orderByDesc(UpgradeTask::getUpdatedAt).last("LIMIT " + safeLimit);
        return taskMapper.selectList(query);
    }

    public void updateTaskStatus(String agentId, String status, String error, Integer progress) {
        if (!StringUtils.hasText(agentId) || !StringUtils.hasText(status)) {
            throw new BusinessException("agentId 与 status 不能为空");
        }
        // Agent 只能推进任务状态，不允许把它改回 PENDING 或乱填
        if (!Set.of("DOWNLOADING", "INSTALLING", "SUCCESS", "FAILED").contains(status)) {
            throw new BusinessException("非法任务状态: " + status);
        }
        UpgradeTask task = taskMapper.selectOne(new LambdaQueryWrapper<UpgradeTask>()
                .eq(UpgradeTask::getAgentId, agentId)
                .in(UpgradeTask::getStatus, "PENDING", "DOWNLOADING", "INSTALLING")
                .last("LIMIT 1"));
        if (task == null) {
            // 任务已终态（如重复回传），幂等忽略
            return;
        }
        task.setStatus(status);
        task.setErrorMessage(error);
        // 终态默认进度 100；中间态未传进度时保持不变
        if ("SUCCESS".equals(status)) {
            task.setProgress(100);
        } else if (progress != null) {
            task.setProgress(Math.max(0, Math.min(100, progress)));
        }
        taskMapper.updateById(task);
        log.info("升级任务状态更新: agent={} task={} status={} progress={} error={}",
                agentId, task.getId(), status, task.getProgress(), error);
    }

    private UpgradePackage requirePackage(String id) {
        UpgradePackage pkg = packageMapper.selectById(id);
        if (pkg == null) {
            throw new BusinessException("升级包不存在");
        }
        return pkg;
    }

    private Path resolveFile(UpgradePackage pkg) {
        String fileName = StringUtils.hasText(pkg.getFileName()) ? pkg.getFileName() : "package.bin";
        return Paths.get(uploadPath).toAbsolutePath().normalize()
                .resolve(pkg.getId())
                .resolve(Paths.get(fileName).getFileName().toString());
    }

    private String sha256(Path path) {
        try (InputStream in = Files.newInputStream(path)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) != -1) {
                digest.update(buffer, 0, read);
            }
            StringBuilder sb = new StringBuilder();
            for (byte b : digest.digest()) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new BusinessException("计算文件校验值失败: " + e.getMessage());
        }
    }
}
