package com.zifang.z.meta.web.api;

import com.zifang.util.core.meta.Result;
import com.zifang.z.meta.api.annotation.BizApi;
import com.zifang.z.meta.web.asset.ApiAssetModels;
import com.zifang.z.meta.web.asset.ApiAssetService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 跨仓 OpenAPI 资产归纳控制器。
 *
 * <p>meta 侧主动感知本进程、显式配置仓库与 Z-Config 命名中心注册的所有仓，
 * 抓取各自的 OpenAPI 文档并归纳成统一资产台账：仓库摘要、接口清单、数据模型、标签分布与遗留问题。</p>
 */
@RestController
@RequestMapping("/api/meta/assets")
@ConditionalOnProperty(prefix = "z.meta.assets", name = "enabled", havingValue = "true", matchIfMissing = true)
public class ApiAssetController {

    private final ApiAssetService apiAssetService;

    public ApiAssetController(ApiAssetService apiAssetService) {
        this.apiAssetService = apiAssetService;
    }

    /**
     * 跨仓资产总览：仓库摘要、全局汇总、方法分布、标签分布与感知来源状态。
     *
     * @return 资产总览
     */
    @GetMapping("/overview")
    @BizApi(summary = "跨仓 API 资产总览", description = "跨仓 API 资产总览：仓库摘要、全局汇总、方法分布、标签分布与感知来源状态。", tags = { "z-meta" })
    public Result<ApiAssetModels.Overview> overview() {
        return Result.success(apiAssetService.overview());
    }

    /**
     * 已感知仓库清单。
     *
     * @return 仓库资产摘要列表
     */
    @GetMapping("/repos")
    @BizApi(summary = "已感知仓库清单", description = "已感知仓库清单。", tags = { "z-meta" })
    public Result<List<ApiAssetModels.RepoAsset>> repos() {
        return Result.success(apiAssetService.repos());
    }

    /**
     * 跨仓接口资产清单，可按仓库 / 方法 / 标签 / 关键词过滤。
     *
     * @param repo    仓库名（可选）
     * @param method  HTTP 方法（可选）
     * @param tag     标签（可选）
     * @param keyword 关键词（可选）
     * @return 接口资产列表
     */
    @GetMapping("/endpoints")
    @BizApi(summary = "跨仓接口资产清单", description = "跨仓接口资产清单，可按仓库 / 方法 / 标签 / 关键词过滤。", tags = { "z-meta" })
    public Result<List<ApiAssetModels.EndpointAsset>> endpoints(
            @RequestParam(required = false) String repo,
            @RequestParam(required = false) String method,
            @RequestParam(required = false) String tag,
            @RequestParam(required = false) String keyword) {
        return Result.success(apiAssetService.endpoints(repo, method, tag, keyword));
    }

    /**
     * 跨仓数据模型资产清单，可按仓库 / 关键词过滤。
     *
     * @param repo    仓库名（可选）
     * @param keyword 关键词（可选）
     * @return 数据模型资产列表
     */
    @GetMapping("/models")
    @BizApi(summary = "跨仓数据模型资产清单", description = "跨仓数据模型资产清单，可按仓库 / 关键词过滤。", tags = { "z-meta" })
    public Result<List<ApiAssetModels.ModelAsset>> models(
            @RequestParam(required = false) String repo,
            @RequestParam(required = false) String keyword) {
        return Result.success(apiAssetService.models(repo, keyword));
    }

    /**
     * 强制刷新资产快照（忽略 TTL 缓存重新感知各仓）。
     *
     * @return 刷新后的资产总览
     */
    @PostMapping("/refresh")
    @BizApi(summary = "强制刷新跨仓资产快照", description = "强制刷新资产快照（忽略 TTL 缓存重新感知各仓）。", tags = { "z-meta" })
    public Result<ApiAssetModels.Overview> refresh() {
        return Result.success(apiAssetService.refresh());
    }
}
