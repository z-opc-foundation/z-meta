package com.zifang.z.meta.openapi.web;

import com.zifang.util.core.meta.Result;
import com.zifang.z.meta.api.annotation.BizApi;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.util.ClassUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 自研 OpenAPI 文档 UI —— 零第三方依赖的 Swagger UI 等价能力。
 *
 * <p>页面、样式、脚本全部落在 z-meta-web 自己的 classpath 资源里
 * （{@code META-INF/meta-openapi-ui/}），不引 swagger-ui、不引 CDN。
 * 能力对齐 Swagger UI：按 tag 分组浏览、搜索过滤、参数/请求体表单、Try it out 真实发包、
 * cURL 生成、鉴权（Bearer / Basic / API Key）、Schema 模型展开、外部 spec URL 加载、深链。</p>
 *
 * @author zifang
 * @since 1.2.0
 */
@RestController
@RequestMapping("/api/meta/openapi-ui")
public class MetaOpenApiUiController {

    private static final String RESOURCE_ROOT = "META-INF/meta-openapi-ui/";

    @Value("${z.meta.assets.enabled:true}")
    private boolean assetsEnabled = true;

    /**
     * UI 页面。
     */
    @GetMapping({"", "/", "/index.html"})
    @BizApi(summary = "自研 OpenAPI 文档 UI", description = "零第三方依赖的 API 文档与在线调试页面。", tags = {"z-meta"})
    public ResponseEntity<byte[]> index() throws IOException {
        return resource("index.html", MediaType.parseMediaType("text/html;charset=UTF-8"));
    }

    /**
     * UI 脚本。
     */
    @GetMapping("/app.js")
    public ResponseEntity<byte[]> appJs() throws IOException {
        return resource("app.js", MediaType.parseMediaType("application/javascript;charset=UTF-8"));
    }

    /**
     * UI 样式。
     */
    @GetMapping("/app.css")
    public ResponseEntity<byte[]> appCss() throws IOException {
        return resource("app.css", MediaType.parseMediaType("text/css;charset=UTF-8"));
    }

    /**
     * UI 引导配置：默认文档地址（相对当前 context-path）。
     */
    @GetMapping("/config")
    @BizApi(summary = "OpenAPI UI 引导配置", description = "返回默认 OpenAPI 文档地址与标题。", tags = {"z-meta"})
    public Result<Map<String, Object>> config(HttpServletRequest request) {
        String ctx = request.getContextPath() == null ? "" : request.getContextPath();
        Map<String, Object> cfg = new LinkedHashMap<>();
        cfg.put("specUrl", ctx + "/api/meta/openapi.json");
        cfg.put("title", "z-meta 元数据 API 文档");
        cfg.put("uiBase", ctx + "/api/meta/openapi-ui");
        boolean assetControllerPresent = ClassUtils.isPresent(
                "com.zifang.z.meta.web.api.ApiAssetController", getClass().getClassLoader());
        cfg.put("assetsEnabled", assetsEnabled && assetControllerPresent);
        return Result.success(cfg);
    }

    private ResponseEntity<byte[]> resource(String name, MediaType mediaType) throws IOException {
        ClassPathResource res = new ClassPathResource(RESOURCE_ROOT + name);
        InputStream in = res.getInputStream();
        try {
            byte[] bytes = in.readAllBytes();
            return ResponseEntity.ok()
                    .contentType(mediaType)
                    .header(HttpHeaders.CACHE_CONTROL, "no-cache")
                    .body(bytes);
        } finally {
            in.close();
        }
    }
}
