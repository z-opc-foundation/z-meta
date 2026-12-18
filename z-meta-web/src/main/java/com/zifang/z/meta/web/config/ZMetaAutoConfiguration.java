package com.zifang.z.meta.web.config;

import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;

/**
 * z-meta 模块自动配置入口
 *
 * <p>只扫 DB 版 z-meta-web / z-meta-core 的组件：
 * <ul>
 *   <li>{@code com.zifang.z.meta.web}：DB 控制器、MetaModuleDataSource、ZMetaDataSourceConfig、MetaSiteInitProvider</li>
 *   <li>{@code com.zifang.z.meta.core.domain.service} / {@code com.zifang.z.meta.core.resource}：Service 与资源台账</li>
 * </ul>
 * 不再扫 {@code com.zifang.z.meta} 全包：自研 OpenAPI 的采集器/文档/UI 控制器由
 * {@code z-meta-openapi} 的自动装配提供，本类不该把它们重复扫进来；纯 starter
 * 也不加载本类，从而无需数据源即可启动。</p>
 */
@Configuration
@ComponentScan(basePackages = {
        "com.zifang.z.meta.web",
        "com.zifang.z.meta.core.domain.service",
        "com.zifang.z.meta.core.resource"
})
public class ZMetaAutoConfiguration {

    /**
     * 板块资产自上报声明 (4A 资产台账)。实际是否上报听宿主 z.ctc.asset.enabled
     * (z-ctc-asset-starter 装配层闸门), 本 bean 只挂声明, 缺 starter 依赖时也不受影响。
     */
    @org.springframework.context.annotation.Bean("zmeta_asset_manifest_provider")
    public MetaAssetManifestProvider zmetaAssetManifestProvider() {
        return new MetaAssetManifestProvider();
    }
}
