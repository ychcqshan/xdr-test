package com.xdr.common.datascope;

import com.xdr.common.dto.ApiResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestTemplate;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 终端归属解析与归属校验：把 agentId 翻译成"这台机器属于哪个单位"。
 *
 * <h3>为什么放在 common</h3>
 * 归属校验是横跨多个服务的同一件事。资产与告警服务可以自己查表（它们的库里有单位列），
 * 但基线、合规服务连的是各自的库，表上**没有**可用的单位列
 * （{@code baseline} 预留了 unit_level1..4，却从来没有一处写入，恒为 NULL），
 * 只能回到 asset-service 取权威归属。若每个服务各写一份"取归属 + 判归属"，
 * 很快就会在容错细节上分叉，而分叉的那一份不会报错，只会安静地多给或少给数据。
 * 因此把实现集中在这里，{@link DataScope#allows} 负责判定口径，本类负责取数。
 *
 * <h3>为什么自建 RestTemplate 而不是复用各服务的 Bean</h3>
 * 本类被所有服务共享，而部分服务（如合规服务）根本没有定义 RestTemplate Bean。
 * 依赖注入一个可能不存在的 Bean 会让服务启动失败；自建则与调用方配置解耦，
 * 代价只是多一个短连接池——归属查询是低频小请求，这个代价可以接受。
 * 必须带 {@link DataScopeHeaderInterceptor}：把当前用户身份透传给 asset-service，
 * 否则下游取不到上下文，将来若内部接口也做裁剪就会静默失效。
 *
 * <h3>取不到归属时怎么办——这里刻意选择"放行"</h3>
 * asset 服务不可用、或该 agentId 尚未在资产表登记（探针刚注册还没上报）时，
 * 归属是**未知**而不是"不属于你"。此时：
 * <ul>
 *   <li>若按越权拒绝，asset 抖动一次，基线页/合规页对全部非管理员用户变成空白，
 *       而学习与成稿是后台流程，用户会以为数据丢了；</li>
 *   <li>若放行，最坏情况是某个用户能看到一台归属尚未登记的新机器的数据——
 *       而那台机器此刻还没有归属可言，看不到任何其他单位的既有数据。</li>
 * </ul>
 * 两害相权取放行。这与 {@link DataScope#current()} 在无身份头时返回不限制是同一取向：
 * 可用性事故比理论越权更早发生、更难解释。真正的兜底是"探针注册即落 asset 行"，窗口期很短。
 */
@Slf4j
@Component
public class AssetOwnershipGuard {

    /** 与网关、其他服务间调用保持同一套超时取值 */
    private static final int CONNECT_TIMEOUT_MS = 2000;

    private static final int READ_TIMEOUT_MS = 5000;

    private static final long TTL_MILLIS = 5 * 60 * 1000L;

    /** 缓存的空结果只保留 30 秒：探针刚注册时归属可能马上就有了，不能让空结果压 5 分钟 */
    private static final long NEGATIVE_TTL_MILLIS = 30_000L;

    private final RestTemplate restTemplate;

    @Value("${xdr.services.asset-url:http://localhost:8002}")
    private String assetServiceUrl;

    /** 归属缓存：agentId -> 归属快照 */
    private final Map<String, CachedOwner> cache = new ConcurrentHashMap<>();

    public AssetOwnershipGuard() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(CONNECT_TIMEOUT_MS);
        factory.setReadTimeout(READ_TIMEOUT_MS);
        this.restTemplate = new RestTemplate(factory);
        this.restTemplate.getInterceptors().add(new DataScopeHeaderInterceptor());
    }

    /** 当前登录用户是否可以看到这台终端的相关数据 */
    public boolean visible(String agentId) {
        if (!StringUtils.hasText(agentId)) {
            return false;
        }
        DataScope scope = DataScope.current();
        // 不受限时直接放行，**不发起归属查询**：
        // 探针每 10 秒轮询一次 active/{agentId}，管理员列表页每条也要判一次，
        // 这些场景下归属查询的结果完全用不上，白跑一遍跨服务 HTTP 只是浪费。
        if (scope.isUnrestricted()) {
            return true;
        }
        return visible(agentId, scope, ownerOf(agentId));
    }

    /**
     * 用外部已取好的归属快照判定可见性。
     *
     * 列表场景下每条都要判定，若每条都走 {@link #visible(String)} 会重复取 scope；
     * 更重要的是外部需要复用同一份归属做筛选与回填，分成几次解析会看到不一致的快照。
     */
    public boolean visible(String agentId, DataScope scope, Owner owner) {
        if (!StringUtils.hasText(agentId)) {
            return false;
        }
        if (scope.isUnrestricted()) {
            return true;
        }
        if (owner == null || owner.unknown()) {
            // 归属未知：按类注释的理由放行
            return true;
        }
        return scope.allows(owner.unit1(), owner.unit2(), owner.unit3(), owner.unit4());
    }

    /** 越权时统一报错，措辞与调用方对象保持一致以免暴露 id 有效性 */
    public void assertVisible(String agentId, String objectName) {
        if (!visible(agentId)) {
            throw new com.xdr.common.exception.BusinessException(objectName + "不存在");
        }
    }

    /** 取归属快照；未登记或取数失败时返回 null */
    public Owner ownerOf(String agentId) {
        if (!StringUtils.hasText(agentId)) {
            return null;
        }
        long now = System.currentTimeMillis();
        CachedOwner hit = cache.get(agentId);
        if (hit != null && hit.expiresAt > now) {
            return hit.owner;
        }
        Owner fetched;
        try {
            fetched = fetch(agentId);
        } catch (Exception e) {
            log.warn("取终端归属失败，本次按可见处理: agent={} err={}", agentId, e.toString());
            fetched = null;
        }
        long ttl = (fetched == null || fetched.unknown()) ? NEGATIVE_TTL_MILLIS : TTL_MILLIS;
        cache.put(agentId, new CachedOwner(fetched, now + ttl));
        return fetched;
    }

    private Owner fetch(String agentId) {
        String url = String.format("%s/api/v1/assets/internal/owner/%s", assetServiceUrl, agentId);
        ResponseEntity<ApiResponse<Map<String, Object>>> response = restTemplate.exchange(
                url, HttpMethod.GET, null,
                new ParameterizedTypeReference<ApiResponse<Map<String, Object>>>() {
                });
        if (response != null && response.getBody() != null && response.getBody().getCode() == 200) {
            Map<String, Object> data = response.getBody().getData();
            return data == null ? null : Owner.of(data);
        }
        return null;
    }

    /** 归属快照。字段可能为 null，表示该级未登记 */
    public record Owner(String unit1, String unit2, String unit3, String unit4,
            String responsiblePerson) {

        static Owner of(Map<String, Object> raw) {
            return new Owner(
                    str(raw.get("unitLevel1")),
                    str(raw.get("unitLevel2")),
                    str(raw.get("unitLevel3")),
                    str(raw.get("unitLevel4")),
                    str(raw.get("responsiblePerson")));
        }

        /** 连一级单位都没有 = 资产表里还没登记，归属未知 */
        boolean unknown() {
            return !StringUtils.hasText(unit1);
        }

        private static String str(Object v) {
            return v == null ? null : String.valueOf(v);
        }
    }

    private record CachedOwner(Owner owner, long expiresAt) {
    }
}
