package com.zifang.z.meta.openapi.config;

import com.zifang.z.meta.core.collector.ApiContractCollector;
import com.zifang.z.meta.core.collector.BizModelCollector;
import com.zifang.z.meta.core.openapi.OpenApiDocumentGenerator;
import com.zifang.z.meta.openapi.web.MetaDocumentController;
import com.zifang.z.meta.openapi.web.MetaOpenApiUiController;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * 自研 OpenAPI 纯能力自动装配。
 *
 * <p>只依赖 Spring MVC / Jackson，不扫 DB 相关包，也不要求 DataSource 存在：
 * z-meta-starter 单独引入即可得到 OpenAPI 文档、Try it out UI 与仓库自述端点；
 * z-meta-web 引入时同样由此装配纯能力，避免 {@code @ComponentScan("com.zifang.z.meta")}
 * 误扫到数据源/MyBatis 组件。</p>
 *
 * @author zifang
 * @since 1.0.2
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class ZMetaOpenApiAutoConfiguration {

    /**
     * 解析采集器扫描包前缀：显式 {@code z.repo.package} 优先，未配置时退回
     * {@link BizModelCollector#DEFAULT_SCAN_PACKAGE}（扫全组织，兼容历史行为）。
     *
     * @param environment Spring 环境
     * @return 扫描包前缀
     */
    static String resolveScanPackage(Environment environment) {
        String configured = environment.getProperty("z.repo.package", "").trim();
        return configured.isEmpty() ? BizModelCollector.DEFAULT_SCAN_PACKAGE : configured;
    }

    /**
     * 业务模型采集器。
     *
     * @param environment Spring 环境
     * @return 采集器
     */
    @Bean
    @ConditionalOnMissingBean
    public BizModelCollector bizModelCollector(Environment environment) {
        return new BizModelCollector(resolveScanPackage(environment));
    }

    /**
     * 接口契约采集器。
     *
     * @param environment Spring 环境
     * @return 采集器
     */
    @Bean
    @ConditionalOnMissingBean
    public ApiContractCollector apiContractCollector(Environment environment) {
        return new ApiContractCollector(resolveScanPackage(environment));
    }

    /**
     * 自研 OpenAPI 文档生成器。
     *
     * @param modelCollector 模型采集器
     * @param apiCollector   契约采集器
     * @return 文档生成器
     */
    @Bean
    @ConditionalOnMissingBean
    public OpenApiDocumentGenerator openApiDocumentGenerator(BizModelCollector modelCollector,
                                                             ApiContractCollector apiCollector,
                                                             Environment environment) {
        String title = environment.getProperty("z.meta.openapi.title",
                environment.getProperty("z.repo.name",
                        environment.getProperty("spring.application.name", "z-meta 元数据 API")));
        String version = environment.getProperty("z.meta.openapi.version",
                environment.getProperty("z.repo.version",
                        environment.getProperty("info.version", "1.1.0")));
        String serverUrl = environment.getProperty("z.meta.openapi.server-url", "");
        if (serverUrl.trim().isEmpty()) {
            String ctx = environment.getProperty("server.servlet.context-path", "").trim();
            if (ctx.endsWith("/")) ctx = ctx.substring(0, ctx.length() - 1);
            if (!ctx.isEmpty() && !ctx.startsWith("/")) ctx = "/" + ctx;
            serverUrl = ctx;
        }
        return new OpenApiDocumentGenerator(modelCollector, apiCollector, title, version, serverUrl);
    }

    /**
     * OpenAPI 文档 / 因果链 / 方法元数据控制器。
     *
     * @return 控制器
     */
    @Bean
    @ConditionalOnMissingBean(name = "metaDocumentController")
    public MetaDocumentController metaDocumentController() {
        return new MetaDocumentController();
    }

    /**
     * 自研 OpenAPI 文档 UI 控制器。
     *
     * @return 控制器
     */
    @Bean
    @ConditionalOnMissingBean(name = "metaOpenApiUiController")
    public MetaOpenApiUiController metaOpenApiUiController() {
        return new MetaOpenApiUiController();
    }
}
