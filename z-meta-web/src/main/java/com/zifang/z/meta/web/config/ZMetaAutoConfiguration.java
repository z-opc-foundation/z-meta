package com.zifang.z.meta.web.config;

import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;

/**
 * z-meta 模块自动配置入口
 */
@Configuration
@ComponentScan(basePackages = "com.zifang.z.meta")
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
