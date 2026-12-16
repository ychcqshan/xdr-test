package com.xdr.upgrade.controller;

import com.xdr.common.dto.ApiResponse;
import com.xdr.common.exception.BusinessException;
import com.xdr.upgrade.model.UpgradePackage;
import com.xdr.upgrade.model.UpgradeTask;
import com.xdr.upgrade.service.UpgradeService;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.Resource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/upgrades")
@RequiredArgsConstructor
public class UpgradeController {

    private final UpgradeService upgradeService;

    @GetMapping("/packages")
    public ApiResponse<List<UpgradePackage>> listPackages() {
        return ApiResponse.ok(upgradeService.listPackages());
    }

    @PostMapping("/packages")
    public ApiResponse<Void> savePackage(@RequestBody UpgradePackage pkg) {
        upgradeService.savePackage(pkg);
        return ApiResponse.ok();
    }

    /** 上传升级包，落盘同时计算 SHA-256 */
    @PostMapping("/packages/upload")
    public ApiResponse<UpgradePackage> uploadPackage(
            @RequestParam("file") MultipartFile file,
            @RequestParam String version,
            @RequestParam(required = false) String platform,
            @RequestParam(required = false) String arch,
            @RequestParam(required = false) String releaseNotes) {
        return ApiResponse.ok(upgradeService.uploadPackage(file, version, platform, arch, releaseNotes));
    }

    /** 下载升级包，响应头携带校验值供客户端二次核验 */
    /** 探针下载：直接下发打包产物，避免前端依赖 nginx 静态目录 */
    @GetMapping("/agent/{platform}")
    public ResponseEntity<Resource> downloadAgent(@PathVariable String platform) {
        Resource resource = upgradeService.loadAgentPackage(platform);
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_OCTET_STREAM);
        headers.setContentDisposition(ContentDisposition.attachment()
                .filename(upgradeService.agentFileName(platform), StandardCharsets.UTF_8)
                .build());
        return ResponseEntity.ok().headers(headers).body(resource);
    }

    /**
     * 换取一次性下载票据（需管理端登录）。
     * 前端把返回的 url 交给浏览器做原生下载，避免 22MB 先读进内存再保存。
     */
    @GetMapping("/agent/{platform}/ticket")
    public ApiResponse<Map<String, Object>> agentDownloadTicket(@PathVariable String platform) {
        return ApiResponse.ok(upgradeService.createAgentDownloadTicket(platform));
    }

    /** 凭票据下载（网关白名单，票据本身即凭证，5 分钟一次性） */
    @GetMapping("/agent-download/{ticket}")
    public ResponseEntity<Resource> downloadAgentByTicket(@PathVariable String ticket) {
        UpgradeService.AgentDownload dl = upgradeService.consumeAgentTicket(ticket);
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_OCTET_STREAM);
        headers.setContentDisposition(ContentDisposition.attachment()
                .filename(dl.fileName(), StandardCharsets.UTF_8)
                .build());
        return ResponseEntity.ok().headers(headers).body(dl.resource());
    }

    @GetMapping("/packages/{id}/download")
    public ResponseEntity<Resource> downloadPackage(@PathVariable String id) {
        Resource resource = upgradeService.loadPackageFile(id);
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_OCTET_STREAM);
        if (resource.getFilename() != null) {
            headers.setContentDisposition(ContentDisposition.attachment()
                    .filename(resource.getFilename(), StandardCharsets.UTF_8)
                    .build());
        }
        headers.set("X-Checksum-SHA256",
                String.valueOf(upgradeService.verifyPackage(id).get("expected")));
        return ResponseEntity.ok().headers(headers).body(resource);
    }

    /** 重新计算文件哈希并与库中记录比对 */
    @GetMapping("/packages/{id}/verify")
    public ApiResponse<Map<String, Object>> verifyPackage(@PathVariable String id) {
        return ApiResponse.ok(upgradeService.verifyPackage(id));
    }

    /** 灰度下发升级任务：percent < 100 时按列表顺序取前 N 个 Agent */
    @PostMapping("/packages/{id}/rollout")
    public ApiResponse<Map<String, Object>> rollout(
            @PathVariable String id,
            @RequestBody Map<String, Object> body) {
        @SuppressWarnings("unchecked")
        List<String> agentIds = (List<String>) body.get("agentIds");
        Integer percent = body.get("percent") == null ? null
                : Integer.valueOf(String.valueOf(body.get("percent")));
        return ApiResponse.ok(upgradeService.createTasks(id, agentIds, percent));
    }

    /** 获取Agent待处理的升级任务（含升级包元数据与下载地址） */
    @GetMapping("/tasks/pending/{agentId}")
    public ApiResponse<Map<String, Object>> getPendingTask(@PathVariable String agentId) {
        return ApiResponse.ok(upgradeService.getPendingUpgradeDetail(agentId));
    }

    /** 任务列表（管理端实时流） */
    @GetMapping("/tasks")
    public ApiResponse<List<UpgradeTask>> listTasks(
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "50") int limit) {
        return ApiResponse.ok(upgradeService.listTasks(status, limit));
    }

    /**
     * Agent回传升级状态。
     * 走网关时身份由网关注入的 X-Agent-Id 决定，忽略请求体/参数里的 agentId，防止越权改他人任务。
     */
    @PostMapping("/tasks/status")
    public ApiResponse<Void> updateStatus(
            @RequestHeader(value = "X-Agent-Id", required = false) String headerAgentId,
            @RequestParam(required = false) String agentId,
            @RequestParam String status,
            @RequestParam(required = false) String error,
            @RequestParam(required = false) Integer progress) {
        String who = StringUtils.hasText(headerAgentId) ? headerAgentId : agentId;
        if (!StringUtils.hasText(who)) {
            throw new BusinessException("缺少 agentId");
        }
        upgradeService.updateTaskStatus(who, status, error, progress);
        return ApiResponse.ok();
    }
}
