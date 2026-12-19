package com.zifang.z.meta.web.asset;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zifang.z.meta.web.api.ApiAssetController;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 跨仓资产接口的 HTTP 级自守卫。
 */
class ApiAssetControllerTest {

    private HttpServer repoServer;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() throws Exception {
        repoServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        repoServer.createContext("/", exchange -> {
            if ("/api/meta/openapi.json".equals(exchange.getRequestURI().getPath())) {
                respond(exchange, "{\"openapi\":\"3.1.0\",\"info\":{\"title\":\"演示\",\"version\":\"1.0\"},"
                        + "\"paths\":{\"/ping\":{\"get\":{\"summary\":\"ping\",\"tags\":[\"demo\"],\"responses\":{\"200\":{\"description\":\"ok\"}}}}},"
                        + "\"components\":{\"schemas\":{\"Demo\":{\"title\":\"演示模型\",\"properties\":{\"id\":{\"type\":\"string\"}}}}}}");
            } else {
                respond(exchange, "{\"success\":false}");
            }
        });
        repoServer.start();

        ApiAssetProperties props = new ApiAssetProperties();
        props.setRepos(List.of("demo=http://127.0.0.1:" + repoServer.getAddress().getPort()));
        props.setIncludeSelf(false);
        props.setNamingEnabled(false);
        props.setHistoryEnabled(false);
        ApiAssetService service = new ApiAssetService(props, new MockEnvironment(), null);
        mockMvc = MockMvcBuilders.standaloneSetup(new ApiAssetController(service)).build();
    }

    @AfterEach
    void tearDown() {
        if (repoServer != null) repoServer.stop(0);
    }

    @Test
    @DisplayName("GET /api/meta/assets/overview 返回跨仓资产总览")
    void overview() throws Exception {
        mockMvc.perform(get("/api/meta/assets/overview"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.summary.repoCount").value(1))
                .andExpect(jsonPath("$.data.summary.endpointCount").value(1))
                .andExpect(jsonPath("$.data.repos[0].name").value("demo"))
                .andExpect(jsonPath("$.data.repos[0].status").value("ok"))
                .andExpect(jsonPath("$.data.tags[0].name").value("demo"));
    }

    @Test
    @DisplayName("GET /api/meta/assets/endpoints 支持按仓库/方法/标签过滤")
    void endpointsFiltered() throws Exception {
        mockMvc.perform(get("/api/meta/assets/endpoints")
                        .param("repo", "demo")
                        .param("method", "GET")
                        .param("tag", "demo"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].repo").value("demo"))
                .andExpect(jsonPath("$.data[0].method").value("GET"))
                .andExpect(jsonPath("$.data[0].path").value("/ping"));
        mockMvc.perform(get("/api/meta/assets/endpoints").param("method", "POST"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(0));
    }

    @Test
    @DisplayName("GET /api/meta/assets/models 与 POST /refresh 正常返回")
    void modelsAndRefresh() throws Exception {
        mockMvc.perform(get("/api/meta/assets/models").param("repo", "demo"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].code").value("Demo"));
        mockMvc.perform(post("/api/meta/assets/refresh"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.summary.repoCount").value(1));
        mockMvc.perform(get("/api/meta/assets/repos"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].name").value("demo"));
        mockMvc.perform(get("/api/meta/assets/history"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(0));
        mockMvc.perform(get("/api/meta/assets/diff"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.message").isNotEmpty());
        mockMvc.perform(get("/api/meta/assets/export"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.overview.summary.repoCount").value(1))
                .andExpect(jsonPath("$.data.endpoints.length()").value(1));
    }

    @Test
    @DisplayName("契约校验与安全检查接口可经 HTTP 访问")
    void contractValidateAndSecurity() throws Exception {
        mockMvc.perform(post("/api/meta/assets/contract/validate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"repo\":\"demo\",\"method\":\"GET\",\"path\":\"/ping\",\"body\":{}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.matched").value(true))
                .andExpect(jsonPath("$.data.valid").value(true));
        mockMvc.perform(post("/api/meta/assets/contract/validate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"repo\":\"demo\",\"method\":\"GET\",\"path\":\"/missing\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.matched").value(false))
                .andExpect(jsonPath("$.data.message").isNotEmpty());
        mockMvc.perform(get("/api/meta/assets/security").param("repo", "demo"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.repo").value("demo"))
                .andExpect(jsonPath("$.data.totalEndpoints").value(1))
                .andExpect(jsonPath("$.data.checks[?(@.id=='manual')]").doesNotExist())
                .andExpect(jsonPath("$.data.checks[?(@.id=='transport-https')].status").value("manual"));
    }

    private static void respond(HttpExchange exchange, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json;charset=UTF-8");
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }
}
