package com.zifang.z.meta.web.api;

import com.zifang.z.meta.api.annotation.BizApi;
import com.zifang.z.meta.web.asset.ApiAssetModels;
import com.zifang.z.meta.web.asset.ApiAssetService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * OpenAPI 驱动的 Mock Server：按已归纳的接口响应 schema 生成示例 JSON。
 */
@RestController
@RequestMapping("/api/meta/assets/mock")
@ConditionalOnProperty(prefix = "z.meta.assets", name = "enabled", havingValue = "true", matchIfMissing = true)
public class ApiMockController {

    private static final String PREFIX = "/api/meta/assets/mock/";

    private final ApiAssetService apiAssetService;

    public ApiMockController(ApiAssetService apiAssetService) {
        this.apiAssetService = apiAssetService;
    }

    @GetMapping("/{repo}/**")
    @BizApi(summary = "Mock GET 接口", description = "按接口响应 schema 生成 GET Mock 响应，可用 status 指定状态码。", tags = { "z-meta" })
    public ResponseEntity<Object> mockGet(@PathVariable("repo") String repo,
                                          @RequestParam(required = false) Integer status,
                                          HttpServletRequest request) {
        return respond(repo, "GET", status, request);
    }

    @PostMapping("/{repo}/**")
    @BizApi(summary = "Mock POST 接口", description = "按接口响应 schema 生成 POST Mock 响应，可用 status 指定状态码。", tags = { "z-meta" })
    public ResponseEntity<Object> mockPost(@PathVariable("repo") String repo,
                                           @RequestParam(required = false) Integer status,
                                           HttpServletRequest request) {
        return respond(repo, "POST", status, request);
    }

    @PutMapping("/{repo}/**")
    @BizApi(summary = "Mock PUT 接口", description = "按接口响应 schema 生成 PUT Mock 响应，可用 status 指定状态码。", tags = { "z-meta" })
    public ResponseEntity<Object> mockPut(@PathVariable("repo") String repo,
                                          @RequestParam(required = false) Integer status,
                                          HttpServletRequest request) {
        return respond(repo, "PUT", status, request);
    }

    @DeleteMapping("/{repo}/**")
    @BizApi(summary = "Mock DELETE 接口", description = "按接口响应 schema 生成 DELETE Mock 响应，可用 status 指定状态码。", tags = { "z-meta" })
    public ResponseEntity<Object> mockDelete(@PathVariable("repo") String repo,
                                             @RequestParam(required = false) Integer status,
                                             HttpServletRequest request) {
        return respond(repo, "DELETE", status, request);
    }

    @PatchMapping("/{repo}/**")
    @BizApi(summary = "Mock PATCH 接口", description = "按接口响应 schema 生成 PATCH Mock 响应，可用 status 指定状态码。", tags = { "z-meta" })
    public ResponseEntity<Object> mockPatch(@PathVariable("repo") String repo,
                                            @RequestParam(required = false) Integer status,
                                            HttpServletRequest request) {
        return respond(repo, "PATCH", status, request);
    }

    @SuppressWarnings("unchecked")
    private ResponseEntity<Object> respond(String repo, String method, Integer status, HttpServletRequest request) {
        String uri = request.getRequestURI();
        String rest = uri.startsWith(PREFIX) ? uri.substring(PREFIX.length()) : uri;
        int slash = rest.indexOf('/');
        String path = slash >= 0 ? rest.substring(slash) : "/";
        ApiAssetModels.MockResult result = apiAssetService.mock(repo, method, path, status);
        HttpStatus httpStatus = HttpStatus.resolve(result.getStatus());
        if (httpStatus == null) httpStatus = HttpStatus.OK;
        Object body = result.getBody();
        if (!(body instanceof Map)) {
            body = java.util.Collections.singletonMap("data", body);
        }
        String message = result.getMessage() == null ? "" : result.getMessage();
        String encodedMessage = java.net.URLEncoder.encode(message, java.nio.charset.StandardCharsets.UTF_8);
        return ResponseEntity.status(httpStatus)
                .contentType(MediaType.APPLICATION_JSON)
                .header("X-Mock-Matched", String.valueOf(result.isMatched()))
                .header("X-Mock-Message", encodedMessage)
                .body(body);
    }
}
