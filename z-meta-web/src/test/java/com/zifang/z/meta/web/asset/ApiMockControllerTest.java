package com.zifang.z.meta.web.asset;

import com.sun.net.httpserver.HttpServer;
import com.zifang.z.meta.web.api.ApiMockController;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Mock Server 的 HTTP 级自守卫：按契约生成响应、支持状态码选择与未匹配 404。
 */
class ApiMockControllerTest {

    private HttpServer repoServer;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() throws Exception {
        repoServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        repoServer.createContext("/", exchange -> {
            if ("/api/meta/openapi.json".equals(exchange.getRequestURI().getPath())) {
                respond(exchange, """
                        {
                          "openapi": "3.1.0",
                          "info": {"title": "演示", "version": "1.0"},
                          "components": {
                            "schemas": {
                              "Order": {
                                "type": "object",
                                "properties": {
                                  "id": {"type": "string"},
                                  "qty": {"type": "integer"},
                                  "status": {"type": "string", "enum": ["OPEN", "CLOSED"]}
                                }
                              },
                              "Error": {
                                "type": "object",
                                "properties": {"code": {"type": "integer"}, "message": {"type": "string"}}
                              }
                            }
                          },
                          "paths": {
                            "/api/demo/orders": {
                              "get": {
                                "summary": "查订单",
                                "tags": ["demo"],
                                "responses": {
                                  "200": {"description": "ok", "content": {"application/json": {"schema": {"$ref": "#/components/schemas/Order"}}}},
                                  "404": {"description": "not found", "content": {"application/json": {"schema": {"$ref": "#/components/schemas/Error"}}}}
                                }
                              }
                            }
                          }
                        }
                        """);
            } else {
                respond(exchange, "{}");
            }
        });
        repoServer.start();

        ApiAssetProperties props = new ApiAssetProperties();
        props.setRepos(List.of("demo=http://127.0.0.1:" + repoServer.getAddress().getPort()));
        props.setIncludeSelf(false);
        props.setNamingEnabled(false);
        props.setHistoryEnabled(false);
        ApiAssetService service = new ApiAssetService(props, new MockEnvironment(), null);
        mockMvc = MockMvcBuilders.standaloneSetup(new ApiMockController(service)).build();
    }

    @AfterEach
    void tearDown() {
        if (repoServer != null) repoServer.stop(0);
    }

    @Test
    @DisplayName("GET /api/meta/assets/mock/{repo}/** 按响应 schema 生成示例 JSON")
    void mockByContract() throws Exception {
        mockMvc.perform(get("/api/meta/assets/mock/demo/api/demo/orders"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Mock-Matched", "true"))
                .andExpect(header().exists("X-Mock-Message"))
                .andExpect(jsonPath("$.id").value("string"))
                .andExpect(jsonPath("$.qty").value(0))
                .andExpect(jsonPath("$.status").value("OPEN"));
        mockMvc.perform(get("/api/meta/assets/mock/demo/api/demo/orders").param("status", "404"))
                .andExpect(status().isNotFound())
                .andExpect(header().string("X-Mock-Matched", "true"))
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.message").value("string"));
    }

    @Test
    @DisplayName("未匹配路径与未定义状态码返回 404 说明")
    void unmatchedAndUnknownStatus() throws Exception {
        mockMvc.perform(get("/api/meta/assets/mock/demo/api/demo/nope"))
                .andExpect(status().isNotFound())
                .andExpect(header().string("X-Mock-Matched", "false"))
                .andExpect(jsonPath("$.error").isNotEmpty());
        mockMvc.perform(get("/api/meta/assets/mock/demo/api/demo/orders").param("status", "500"))
                .andExpect(status().isNotFound())
                .andExpect(header().string("X-Mock-Matched", "true"))
                .andExpect(jsonPath("$.error").isNotEmpty());
    }

    private static void respond(com.sun.net.httpserver.HttpExchange exchange, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json;charset=UTF-8");
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }
}
