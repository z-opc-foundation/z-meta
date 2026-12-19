package com.zifang.z.meta.web.asset;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import com.zifang.z.meta.core.collector.ApiContractCollector;
import com.zifang.z.meta.core.collector.BizModelCollector;
import com.zifang.z.meta.core.openapi.OpenApiDocumentGenerator;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.mock.env.MockEnvironment;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Comparator;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 跨仓 OpenAPI 资产感知的离线自守卫：用本地 HttpServer 模拟多个仓库，
 * 不依赖真实命名中心或外网。
 */
class ApiAssetServiceTest {

    private final List<HttpServer> servers = new ArrayList<>();

    @AfterEach
    void tearDown() {
        for (HttpServer s : servers) {
            s.stop(0);
        }
        servers.clear();
    }

    @Test
    @DisplayName("显式配置的多仓 OpenAPI 被拉取并归纳成统一资产台账")
    void explicitReposAreAggregated() throws Exception {
        HttpServer serverA = startServer(exchange -> {
            String path = exchange.getRequestURI().getPath();
            if ("/api/meta/openapi.json".equals(path)) {
                respond(exchange, 200, specA());
            } else if ("/api/meta/repo/info".equals(path)) {
                respond(exchange, 200, "{\"code\":200,\"success\":true,\"data\":{\"repo\":\"repo-a\",\"artifactId\":\"z-a\",\"version\":\"1.0.0\",\"gitCommit\":\"abc123\",\"gitBranch\":\"main\"}}");
            } else {
                respond(exchange, 404, "{\"success\":false}");
            }
        });
        HttpServer serverB = startServer(exchange -> {
            String path = exchange.getRequestURI().getPath();
            if ("/api/meta/openapi.json".equals(path)) {
                respond(exchange, 200, specB());
            } else if ("/api/meta/repo/info".equals(path)) {
                respond(exchange, 200, "{\"code\":200,\"success\":true,\"data\":{\"repo\":\"repo-b\",\"artifactId\":\"z-b\",\"version\":\"2.0.0\"}}");
            } else {
                respond(exchange, 404, "{\"success\":false}");
            }
        });

        ApiAssetProperties props = baseProps();
        props.setRepos(List.of("repo-a=" + baseUrl(serverA), baseUrl(serverB)));
        ApiAssetService service = new ApiAssetService(props, new MockEnvironment(), null);

        ApiAssetModels.Overview overview = service.overview();
        ApiAssetModels.Summary summary = overview.getSummary();
        assertEquals(2, summary.getRepoCount());
        assertEquals(2, summary.getOkRepoCount());
        assertEquals(0, summary.getFailedRepoCount());
        assertEquals(5, summary.getEndpointCount());
        assertEquals(3, summary.getUniquePathCount());
        assertEquals(4, summary.getModelCount());
        assertEquals(3, summary.getUniqueModelCount());
        assertEquals(1, summary.getSharedModelCount());
        assertEquals(3, summary.getTagCount());
        assertEquals(1, summary.getCauseCount());
        assertEquals(1, summary.getBizMethodCount());
        assertEquals(4, overview.getMethods().get("GET"));
        assertEquals(1, overview.getMethods().get("POST"));

        assertEquals(2, overview.getRepos().size());
        ApiAssetModels.RepoAsset repoA = overview.getRepos().get(0);
        ApiAssetModels.RepoAsset repoB = overview.getRepos().get(1);
        assertEquals("repo-a", repoA.getName());
        assertEquals("ok", repoA.getStatus());
        assertEquals("服务A", repoA.getTitle());
        assertEquals("z-a", repoA.getArtifactId());
        assertEquals("abc123", repoA.getGitCommit());
        assertEquals(3, repoA.getEndpointCount());
        assertEquals("repo-b", repoB.getName());
        assertEquals("ok", repoB.getStatus());
        assertEquals(2, repoB.getEndpointCount());

        List<ApiAssetModels.EndpointAsset> common = service.endpoints("repo-b", "GET", "common", null);
        assertEquals(1, common.size());
        assertEquals("/api/a/shared", common.get(0).getPath());
        List<ApiAssetModels.EndpointAsset> created = service.endpoints(null, null, null, "建订单");
        assertEquals(1, created.size());
        assertEquals("CREATE", created.get(0).getOperationType());
        assertEquals(Boolean.FALSE, created.get(0).getIdempotent());

        List<ApiAssetModels.ModelAsset> shared = service.models(null, "Shared");
        assertEquals(2, shared.size());
        for (ApiAssetModels.ModelAsset m : shared) {
            assertEquals(2, m.getSharedRepoCount());
            assertEquals(2, m.getSharedRepos().size());
        }
        List<ApiAssetModels.ModelAsset> order = service.models("repo-a", "Order");
        assertEquals(1, order.size());
        assertEquals(2, order.get(0).getFieldCount());
        assertEquals("User", order.get(0).getFields().get(1).getRefModel());
    }

    @Test
    @DisplayName("Z-Config 命名面注册的服务被自动感知")
    void namingRegistryIsDiscovered() throws Exception {
        HttpServer server = startServer(exchange -> {
            String path = exchange.getRequestURI().getPath();
            if ("/api/naming/listServices".equals(path)) {
                assertEquals("secret-token", exchange.getRequestHeaders().getFirst("X-Z-Internal-Token"));
                respond(exchange, 200, "{\"code\":200,\"success\":true,\"data\":[{\"serviceName\":\"z-demo\",\"group\":\"DEFAULT_GROUP\",\"namespace\":\"public\"}]}");
            } else if ("/api/naming/getAllInstances".equals(path)) {
                int port = exchange.getLocalAddress().getPort();
                respond(exchange, 200, "{\"code\":200,\"success\":true,\"data\":[{\"serviceName\":\"z-demo\",\"ip\":\"127.0.0.1\",\"port\":" + port + ",\"healthy\":true,\"enabled\":true}]}");
            } else if ("/api/meta/openapi.json".equals(path)) {
                respond(exchange, 200, "{\"openapi\":\"3.1.0\",\"info\":{\"title\":\"演示服务\",\"version\":\"0.1.0\"},"
                        + "\"paths\":{\"/ping\":{\"get\":{\"summary\":\"ping\",\"tags\":[\"demo\"],\"responses\":{\"200\":{\"description\":\"ok\"}}}}}}");
            } else {
                respond(exchange, 404, "{}");
            }
        });
        ApiAssetProperties props = baseProps();
        props.setNamingEnabled(true);
        props.setNamingServerAddr("127.0.0.1:" + server.getAddress().getPort());
        MockEnvironment env = new MockEnvironment().withProperty("z.config.internal-token", "secret-token");
        ApiAssetService service = new ApiAssetService(props, env, null);

        ApiAssetModels.Overview overview = service.overview();
        assertTrue(overview.getDiscovery().isNamingEnabled());
        assertFalse(overview.getDiscovery().isNamingFailed());
        assertEquals(1, overview.getRepos().size());
        ApiAssetModels.RepoAsset repo = overview.getRepos().get(0);
        assertEquals("z-demo", repo.getName());
        assertEquals("naming", repo.getSource());
        assertEquals("ok", repo.getStatus());
        assertEquals(1, repo.getEndpointCount());
        assertEquals(1, overview.getSummary().getTagCount());
    }

    @Test
    @DisplayName("首选文档 404 时回退 Swagger 常见路径；全部不可达时记录失败原因")
    void fallbackAndFailureAreRecorded() throws Exception {
        HttpServer fallback = startServer(exchange -> {
            String path = exchange.getRequestURI().getPath();
            if ("/v2/api-docs".equals(path)) {
                respond(exchange, 200, "{\"swagger\":\"2.0\",\"info\":{\"title\":\"旧服务\",\"version\":\"0.9.0\"},"
                        + "\"paths\":{\"/old\":{\"get\":{\"summary\":\"旧接口\",\"responses\":{\"200\":{\"description\":\"ok\"}}}}},"
                        + "\"definitions\":{\"OldModel\":{\"title\":\"旧模型\",\"properties\":{\"id\":{\"type\":\"string\"}}}}}");
            } else {
                respond(exchange, 404, "{}");
            }
        });
        HttpServer broken = startServer(exchange -> respond(exchange, 500, "{\"error\":\"boom\"}"));

        ApiAssetProperties props = baseProps();
        props.setRepos(List.of("legacy=" + baseUrl(fallback), "broken=" + baseUrl(broken)));
        ApiAssetService service = new ApiAssetService(props, new MockEnvironment(), null);

        ApiAssetModels.Overview overview = service.overview();
        assertEquals(2, overview.getRepos().size());
        ApiAssetModels.RepoAsset legacy = overview.getRepos().get(0);
        assertEquals("ok", legacy.getStatus());
        assertEquals("/v2/api-docs", legacy.getSpecUrl().replace(baseUrl(fallback), ""));
        assertEquals(1, legacy.getEndpointCount());
        assertEquals(1, legacy.getModelCount());
        ApiAssetModels.RepoAsset failed = overview.getRepos().get(1);
        assertEquals("error", failed.getStatus());
        assertNotNull(failed.getError());
        assertTrue(failed.getError().contains("500"), failed.getError());
        assertEquals(1, overview.getSummary().getOkRepoCount());
        assertEquals(1, overview.getSummary().getFailedRepoCount());
    }


    @Test
    @DisplayName("本进程与显式配置指向同一地址时只统计一次")
    void selfAndExplicitSameUrlAreDeduped() throws Exception {
        HttpServer server = startServer(exchange -> {
            if ("/api/meta/openapi.json".equals(exchange.getRequestURI().getPath())) {
                respond(exchange, 200, "{\"openapi\":\"3.1.0\",\"info\":{\"title\":\"自身\",\"version\":\"1.0\"},\"paths\":{\"/ping\":{\"get\":{\"summary\":\"ping\",\"responses\":{\"200\":{\"description\":\"ok\"}}}}}}");
            } else {
                respond(exchange, 404, "{}");
            }
        });
        ApiAssetProperties props = baseProps();
        props.setIncludeSelf(true);
        props.setSelfName("self-demo");
        props.setRepos(List.of(baseUrl(server)));
        MockEnvironment env = new MockEnvironment()
                .withProperty("local.server.port", String.valueOf(server.getAddress().getPort()));
        StaticListableBeanFactory bf = new StaticListableBeanFactory();
        bf.addBean("generator", new OpenApiDocumentGenerator(new BizModelCollector(), new ApiContractCollector()));
        ObjectProvider<OpenApiDocumentGenerator> provider = bf.getBeanProvider(OpenApiDocumentGenerator.class);
        ApiAssetService service = new ApiAssetService(props, env, provider);
        ApiAssetModels.Overview overview = service.overview();
        assertEquals(1, overview.getRepos().size());
        assertEquals("self", overview.getRepos().get(0).getSource());
        assertEquals("ok", overview.getRepos().get(0).getStatus());
    }


    @Test
    @DisplayName("命名实例 metadata 的 baseUrl/contextPath 被用于拼装目标地址")
    void namingMetadataBaseUrlIsUsed() throws Exception {
        HttpServer server = startServer(exchange -> {
            String path = exchange.getRequestURI().getPath();
            if ("/api/naming/listServices".equals(path)) {
                respond(exchange, 200, "{\"code\":200,\"success\":true,\"data\":[{\"serviceName\":\"z-meta-demo\"}]}");
            } else if ("/api/naming/getAllInstances".equals(path)) {
                int localPort = exchange.getLocalAddress().getPort();
                respond(exchange, 200, "{\"code\":200,\"success\":true,\"data\":[{\"serviceName\":\"z-meta-demo\",\"ip\":\"10.9.9.9\",\"port\":1,"
                        + "\"metadata\":{\"baseUrl\":\"http://127.0.0.1:" + localPort + "\"}}]}");
            } else if ("/api/meta/openapi.json".equals(path)) {
                respond(exchange, 200, "{\"openapi\":\"3.1.0\",\"info\":{\"title\":\"元数据服务\",\"version\":\"1.0\"},"
                        + "\"paths\":{\"/ping\":{\"get\":{\"summary\":\"ping\",\"responses\":{\"200\":{\"description\":\"ok\"}}}}}}");
            } else {
                respond(exchange, 404, "{}");
            }
        });
        ApiAssetProperties props = baseProps();
        props.setNamingEnabled(true);
        props.setNamingServerAddr("127.0.0.1:" + server.getAddress().getPort());
        ApiAssetService service = new ApiAssetService(props, new MockEnvironment(), null);
        ApiAssetModels.Overview overview = service.overview();
        assertEquals(1, overview.getRepos().size());
        assertEquals("z-meta-demo", overview.getRepos().get(0).getName());
        assertEquals(baseUrl(server), overview.getRepos().get(0).getBaseUrl());
        assertEquals("ok", overview.getRepos().get(0).getStatus());
    }

    @Test
    @DisplayName("本进程自产文档按标签/包名拆分为模块仓库条目")
    void selfSpecIsSplitByModule() {
        OpenApiDocumentGenerator generator = new OpenApiDocumentGenerator(new BizModelCollector(), new ApiContractCollector()) {
            @Override
            public Map<String, Object> generate() {
                Map<String, Object> doc = new LinkedHashMap<>();
                doc.put("openapi", "3.1.0");
                doc.put("info", Map.of("title", "聚合文档", "version", "1.0"));
                Map<String, Object> paths = new LinkedHashMap<>();
                Map<String, Object> metaOp = new LinkedHashMap<>();
                metaOp.put("summary", "meta");
                metaOp.put("tags", List.of("z-meta"));
                metaOp.put("operationId", "com.zifang.z.meta.web.ApiAssetController#overview");
                metaOp.put("responses", Map.of("200", Map.of("description", "ok")));
                paths.put("/api/meta/x", Map.of("get", metaOp));
                Map<String, Object> qaOp = new LinkedHashMap<>();
                qaOp.put("summary", "qa");
                qaOp.put("operationId", "com.zifang.z.qa.web.QaController#list");
                qaOp.put("responses", Map.of("200", Map.of("description", "ok")));
                paths.put("/api/qa/list", Map.of("get", qaOp));
                doc.put("paths", paths);
                Map<String, Object> schemas = new LinkedHashMap<>();
                schemas.put("MetaModel", Map.of("title", "元模型", "x-module", "z-meta", "properties", Map.of("id", Map.of("type", "string"))));
                schemas.put("QaCase", Map.of("title", "用例", "x-module", "z-qa", "properties", Map.of("id", Map.of("type", "string"))));
                doc.put("components", Map.of("schemas", schemas));
                doc.put("x-causes", List.of(Map.of("subject", "A", "source", "com.zifang.z.qa.core.Service#run", "object", "B")));
                Map<String, Object> method1 = new LinkedHashMap<>();
                method1.put("module", "z-meta");
                method1.put("declaring_class", "com.zifang.z.meta.web.ApiAssetController");
                method1.put("api", Map.of("tags", List.of("z-meta")));
                Map<String, Object> method2 = new LinkedHashMap<>();
                method2.put("declaring_class", "com.zifang.z.qa.web.QaController");
                doc.put("x-methods", List.of(method1, method2));
                return doc;
            }
        };
        StaticListableBeanFactory bf = new StaticListableBeanFactory();
        bf.addBean("generator", generator);
        ObjectProvider<OpenApiDocumentGenerator> provider = bf.getBeanProvider(OpenApiDocumentGenerator.class);
        ApiAssetProperties props = baseProps();
        props.setIncludeSelf(true);
        ApiAssetService service = new ApiAssetService(props, new MockEnvironment(), provider);
        ApiAssetModels.Overview overview = service.overview();
        assertEquals(2, overview.getRepos().size());
        assertEquals(2, overview.getSummary().getEndpointCount());
        assertEquals(1, overview.getSummary().getCauseCount());
        assertEquals(2, overview.getSummary().getBizMethodCount());
        ApiAssetModels.RepoAsset meta = overview.getRepos().stream().filter(r -> "z-meta".equals(r.getName())).findFirst().orElse(null);
        ApiAssetModels.RepoAsset qa = overview.getRepos().stream().filter(r -> "z-qa".equals(r.getName())).findFirst().orElse(null);
        assertNotNull(meta);
        assertNotNull(qa);
        assertEquals(1, meta.getEndpointCount());
        assertEquals(1, meta.getModelCount());
        assertEquals(1, meta.getBizMethodCount());
        assertEquals(1, qa.getEndpointCount());
        assertEquals(1, qa.getModelCount());
        assertEquals(1, qa.getCauseCount());
        assertEquals(1, qa.getBizMethodCount());
    }

    @Test
    @DisplayName("资产快照持久化后可查历史、对比差异并导出")
    void historyDiffAndExport() throws Exception {
        String specOld = "{\"openapi\":\"3.1.0\",\"info\":{\"title\":\"演示\",\"version\":\"1.0\"},"
                + "\"paths\":{\"/old\":{\"get\":{\"summary\":\"v1\",\"responses\":{\"200\":{\"description\":\"ok\"}}}},"
                + "\"/gone\":{\"get\":{\"summary\":\"gone\",\"responses\":{\"200\":{\"description\":\"ok\"}}}}},"
                + "\"components\":{\"schemas\":{\"OldModel\":{\"title\":\"旧\",\"properties\":{\"id\":{\"type\":\"string\"}}}}}}";
        String specNew = "{\"openapi\":\"3.1.0\",\"info\":{\"title\":\"演示\",\"version\":\"1.1\"},"
                + "\"paths\":{\"/old\":{\"get\":{\"summary\":\"v2\",\"responses\":{\"200\":{\"description\":\"ok\"}}}},"
                + "\"/new\":{\"post\":{\"summary\":\"new\",\"responses\":{\"200\":{\"description\":\"ok\"}}}}},"
                + "\"components\":{\"schemas\":{\"OldModel\":{\"title\":\"旧\",\"properties\":{\"id\":{\"type\":\"string\"}}},"
                + "\"NewModel\":{\"title\":\"新\",\"properties\":{\"id\":{\"type\":\"string\"}}}}}}";
        String[] body = {specOld};
        HttpServer server = startServer(exchange -> {
            if ("/api/meta/openapi.json".equals(exchange.getRequestURI().getPath())) {
                respond(exchange, 200, body[0]);
            } else {
                respond(exchange, 404, "{}");
            }
        });
        Path dir = Files.createTempDirectory("zmeta-asset-history-test");
        try {
            ApiAssetProperties props = baseProps();
            props.setRepos(List.of("demo=" + baseUrl(server)));
            props.setHistoryEnabled(true);
            props.setHistoryDir(dir.toString());
            props.setHistoryLimit(10);
            ApiAssetService service = new ApiAssetService(props, new MockEnvironment(), null);
            service.overview();
            body[0] = specNew;
            service.refresh();
            List<ApiAssetModels.HistoryEntry> history = service.history();
            assertEquals(2, history.size());
            assertTrue(history.get(0).getCreatedAt() >= history.get(1).getCreatedAt());

            ApiAssetModels.DiffResult diff = service.diff("", "");
            assertEquals("", diff.getMessage());
            assertTrue(diff.getAddedEndpoints().contains("demo POST /new"), diff.getAddedEndpoints().toString());
            assertTrue(diff.getRemovedEndpoints().contains("demo GET /gone"), diff.getRemovedEndpoints().toString());
            assertTrue(diff.getChangedEndpoints().contains("demo GET /old"), diff.getChangedEndpoints().toString());
            assertTrue(diff.getAddedModels().contains("demo NewModel"), diff.getAddedModels().toString());

            Map<String, Object> exported = service.export();
            assertNotNull(exported.get("overview"));
            assertNotNull(exported.get("endpoints"));
            assertNotNull(exported.get("models"));
        } finally {
            try (Stream<Path> walk = Files.walk(dir)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (Exception ignored) { }
                });
            }
        }
    }


    @Test
    @DisplayName("语义 diff 识别破坏性变更，Mock/契约校验/安全检查按契约工作")
    @SuppressWarnings("unchecked")
    void semanticDiffMockValidationAndSecurity() throws Exception {
        String specV1 = """
                {
                  "openapi": "3.1.0",
                  "info": {"title": "演示", "version": "1.0"},
                  "security": [{"bearer": []}],
                  "components": {
                    "securitySchemes": {"bearer": {"type": "http", "scheme": "bearer"}},
                    "schemas": {
                      "Customer": {
                        "type": "object",
                        "properties": {"name": {"type": "string"}, "apiToken": {"type": "string"}},
                        "required": ["name"]
                      },
                      "Order": {
                        "type": "object",
                        "properties": {
                          "id": {"type": "string"},
                          "name": {"type": "string"},
                          "secret": {"type": "string"},
                          "status": {"type": "string", "enum": ["OPEN", "CLOSED"]},
                          "customer": {"$ref": "#/components/schemas/Customer"}
                        },
                        "required": ["id", "name"]
                      },
                      "CreateOrder": {
                        "type": "object",
                        "properties": {"name": {"type": "string"}, "qty": {"type": "integer"}},
                        "required": ["name", "qty"]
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
                        "summary": "v1 查订单",
                        "tags": ["demo"],
                        "parameters": [
                          {"name": "id", "in": "query", "required": true, "schema": {"type": "string"}}
                        ],
                        "responses": {
                          "200": {"description": "ok", "content": {"application/json": {"schema": {"$ref": "#/components/schemas/Order"}}}}
                        }
                      },
                      "post": {
                        "summary": "建订单",
                        "tags": ["demo"],
                        "requestBody": {
                          "required": true,
                          "content": {"application/json": {"schema": {"$ref": "#/components/schemas/CreateOrder"}}}
                        },
                        "responses": {
                          "200": {"description": "ok", "content": {"application/json": {"schema": {"$ref": "#/components/schemas/Order"}}}}
                        }
                      }
                    },
                    "/api/demo/orders/{id}": {
                      "delete": {
                        "summary": "删订单",
                        "tags": ["demo"],
                        "x-idempotent": true,
                        "parameters": [
                          {"name": "id", "in": "path", "required": true, "schema": {"type": "string"}}
                        ],
                        "responses": {
                          "200": {"description": "ok", "content": {"application/json": {"schema": {"type": "object", "properties": {"ok": {"type": "boolean"}}}}}}
                        }
                      }
                    },
                    "/api/demo/legacy": {
                      "get": {"summary": "旧接口", "tags": ["demo"], "responses": {"200": {"description": "ok"}}}
                    },
                    "/api/demo/unvalidated": {
                      "get": {
                        "summary": "无校验",
                        "tags": ["demo"],
                        "parameters": [{"name": "keyword", "in": "query"}],
                        "responses": {"200": {"description": "ok"}}
                      }
                    },
                    "/actuator/health": {
                      "get": {
                        "summary": "健康",
                        "security": [],
                        "responses": {"200": {"description": "ok", "content": {"application/json": {"schema": {"type": "object", "properties": {"status": {"type": "string"}}}}}}}
                      }
                    }
                  }
                }
                """;
        String specV2 = """
                {
                  "openapi": "3.1.0",
                  "info": {"title": "演示", "version": "1.1"},
                  "security": [{"bearer": []}],
                  "components": {
                    "securitySchemes": {"bearer": {"type": "http", "scheme": "bearer"}},
                    "schemas": {
                      "Customer": {
                        "type": "object",
                        "properties": {"name": {"type": "string"}, "apiToken": {"type": "string"}},
                        "required": ["name"]
                      },
                      "Order": {
                        "type": "object",
                        "properties": {
                          "id": {"type": "string"},
                          "name": {"type": "integer"},
                          "note": {"type": "string"},
                          "status": {"type": "string", "enum": ["OPEN", "CLOSED"]},
                          "customer": {"$ref": "#/components/schemas/Customer"}
                        },
                        "required": ["id", "name"]
                      },
                      "CreateOrder": {
                        "type": "object",
                        "properties": {"name": {"type": "string"}, "qty": {"type": "string"}},
                        "required": ["name", "qty"]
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
                        "summary": "v2 查订单",
                        "tags": ["demo"],
                        "parameters": [
                          {"name": "id", "in": "query", "required": true, "schema": {"type": "integer"}},
                          {"name": "force", "in": "query", "required": true, "schema": {"type": "boolean"}}
                        ],
                        "responses": {
                          "200": {"description": "ok", "content": {"application/json": {"schema": {"$ref": "#/components/schemas/Order"}}}},
                          "404": {"description": "not found", "content": {"application/json": {"schema": {"$ref": "#/components/schemas/Error"}}}}
                        }
                      },
                      "post": {
                        "summary": "建订单 v2",
                        "tags": ["demo"],
                        "requestBody": {
                          "required": true,
                          "content": {"application/json": {"schema": {"$ref": "#/components/schemas/CreateOrder"}}}
                        },
                        "responses": {
                          "200": {"description": "ok", "content": {"application/json": {"schema": {"$ref": "#/components/schemas/Order"}}}}
                        }
                      }
                    },
                    "/api/demo/orders/{id}": {
                      "delete": {
                        "summary": "删订单",
                        "tags": ["demo"],
                        "x-idempotent": true,
                        "parameters": [
                          {"name": "id", "in": "path", "required": true, "schema": {"type": "string"}}
                        ],
                        "responses": {
                          "200": {"description": "ok", "content": {"application/json": {"schema": {"type": "object", "properties": {"ok": {"type": "boolean"}}}}}}
                        }
                      }
                    },
                    "/api/demo/extra": {
                      "get": {"summary": "新接口", "tags": ["demo"], "responses": {"200": {"description": "ok"}}}
                    },
                    "/api/demo/unvalidated": {
                      "get": {
                        "summary": "无校验",
                        "tags": ["demo"],
                        "parameters": [{"name": "keyword", "in": "query"}],
                        "responses": {"200": {"description": "ok"}}
                      }
                    },
                    "/actuator/health": {
                      "get": {
                        "summary": "健康",
                        "security": [],
                        "responses": {"200": {"description": "ok", "content": {"application/json": {"schema": {"type": "object", "properties": {"status": {"type": "string"}}}}}}}
                      }
                    }
                  }
                }
                """;
        String[] body = {specV1};
        HttpServer server = startServer(exchange -> {
            if ("/api/meta/openapi.json".equals(exchange.getRequestURI().getPath())) {
                respond(exchange, 200, body[0]);
            } else {
                respond(exchange, 404, "{}");
            }
        });
        Path dir = Files.createTempDirectory("zmeta-asset-semantic-test");
        try {
            ApiAssetProperties props = baseProps();
            props.setRepos(List.of("demo=" + baseUrl(server)));
            props.setHistoryEnabled(true);
            props.setHistoryDir(dir.toString());
            props.setHistoryLimit(10);
            ApiAssetService service = new ApiAssetService(props, new MockEnvironment(), null);
            service.overview();
            body[0] = specV2;
            service.refresh();

            ApiAssetModels.DiffResult diff = service.diff("", "");
            List<String> breakingKinds = new ArrayList<>();
            for (ApiAssetModels.SemanticChange c : diff.getBreakingChanges()) breakingKinds.add(c.getKind());
            List<String> nonBreakingKinds = new ArrayList<>();
            for (ApiAssetModels.SemanticChange c : diff.getNonBreakingChanges()) nonBreakingKinds.add(c.getKind());
            assertTrue(breakingKinds.contains("endpoint_removed"), breakingKinds.toString());
            assertTrue(breakingKinds.contains("param_type_changed"), breakingKinds.toString());
            assertTrue(breakingKinds.contains("param_added_required"), breakingKinds.toString());
            assertTrue(breakingKinds.contains("response_field_removed"), breakingKinds.toString());
            assertTrue(breakingKinds.contains("response_field_type_changed"), breakingKinds.toString());
            assertTrue(breakingKinds.contains("request_field_type_changed"), breakingKinds.toString());
            assertTrue(breakingKinds.contains("model_field_removed"), breakingKinds.toString());
            assertTrue(breakingKinds.contains("model_field_type_changed"), breakingKinds.toString());
            assertTrue(nonBreakingKinds.contains("endpoint_added"), nonBreakingKinds.toString());
            assertTrue(nonBreakingKinds.contains("response_code_added"), nonBreakingKinds.toString());
            assertTrue(nonBreakingKinds.contains("response_field_added"), nonBreakingKinds.toString());
            assertTrue(nonBreakingKinds.contains("model_field_added"), nonBreakingKinds.toString());
            assertEquals(diff.getBreakingChanges().size(), diff.getBreakingCount());
            assertEquals(diff.getNonBreakingChanges().size(), diff.getNonBreakingCount());

            ApiAssetModels.MockResult mock = service.mock("demo", "GET", "/api/demo/orders", null);
            assertTrue(mock.isMatched());
            assertEquals(200, mock.getStatus());
            Map<String, Object> mockBody = (Map<String, Object>) mock.getBody();
            assertEquals("string", mockBody.get("id"));
            assertEquals(0, mockBody.get("name"));
            assertEquals("string", mockBody.get("note"));
            assertEquals("OPEN", mockBody.get("status"));
            Map<String, Object> customer = (Map<String, Object>) mockBody.get("customer");
            assertEquals("string", customer.get("name"));
            assertEquals("string", customer.get("apiToken"));

            ApiAssetModels.MockResult mock404 = service.mock("demo", "GET", "/api/demo/orders", 404);
            assertTrue(mock404.isMatched());
            assertEquals(404, mock404.getStatus());
            Map<String, Object> errBody = (Map<String, Object>) mock404.getBody();
            assertEquals(0, errBody.get("code"));
            assertFalse(service.mock("demo", "GET", "/api/demo/nope", null).isMatched());
            assertEquals(404, service.mock("demo", "GET", "/api/demo/orders", 500).getStatus());

            Map<String, Object> validResp = new LinkedHashMap<>();
            validResp.put("repo", "demo");
            validResp.put("method", "GET");
            validResp.put("path", "/api/demo/orders");
            validResp.put("status", 200);
            Map<String, Object> goodBody = new LinkedHashMap<>();
            goodBody.put("id", "o1");
            goodBody.put("name", 5);
            goodBody.put("status", "OPEN");
            goodBody.put("customer", Map.of("name", "c"));
            validResp.put("body", goodBody);
            ApiAssetModels.ContractValidationResult ok = service.validateContract(validResp);
            assertTrue(ok.isValid(), ok.getErrors().toString());
            assertTrue(ok.isMatched());
            assertEquals("200", ok.getStatus());
            assertTrue(ok.getCheckedResponseFields() >= 4);
            Map<String, Object> nullableCustomer = new LinkedHashMap<>();
            nullableCustomer.put("name", "c");
            nullableCustomer.put("apiToken", null);
            Map<String, Object> nullBody = new LinkedHashMap<>(goodBody);
            nullBody.put("note", null);
            nullBody.put("customer", nullableCustomer);
            Map<String, Object> nullCheck = new LinkedHashMap<>(validResp);
            nullCheck.put("body", nullBody);
            assertTrue(service.validateContract(nullCheck).isValid());

            Map<String, Object> badResp = new LinkedHashMap<>(validResp);
            badResp.put("body", Map.of("name", "bad", "status", "NOPE", "customer", Map.of("apiToken", "x")));
            ApiAssetModels.ContractValidationResult bad = service.validateContract(badResp);
            assertFalse(bad.isValid());
            String errorText = String.join(" | ", bad.getErrors());
            assertTrue(errorText.contains("$.id: 缺少必填字段"), errorText);
            assertTrue(errorText.contains("$.name: 期望类型 integer"), errorText);
            assertTrue(errorText.contains("$.status: 值不在枚举范围"), errorText);
            assertTrue(errorText.contains("$.customer.name: 缺少必填字段"), errorText);

            Map<String, Object> reqCheck = new LinkedHashMap<>();
            reqCheck.put("repo", "demo");
            reqCheck.put("method", "POST");
            reqCheck.put("path", "/api/demo/orders");
            reqCheck.put("requestBody", Map.of("name", "abc", "qty", "3"));
            assertTrue(service.validateContract(reqCheck).isValid());
            reqCheck.put("requestBody", Map.of("qty", 3));
            ApiAssetModels.ContractValidationResult badReq = service.validateContract(reqCheck);
            assertFalse(badReq.isValid());
            String reqText = String.join(" | ", badReq.getErrors());
            assertTrue(reqText.contains("缺少必填字段"), reqText);
            assertTrue(reqText.contains("期望类型 string"), reqText);

            Map<String, Object> noMatch = new LinkedHashMap<>();
            noMatch.put("repo", "demo");
            noMatch.put("method", "GET");
            noMatch.put("path", "/api/demo/nope");
            assertFalse(service.validateContract(noMatch).isMatched());

            ApiAssetModels.SecurityReport report = service.securityReport("demo");
            assertEquals("demo", report.getRepo());
            assertEquals("repo", report.getScope());
            assertTrue(report.getTotalEndpoints() >= 5);
            assertEquals(3, report.getFailCount());
            assertEquals(1, report.getWarnCount());
            assertEquals(5, report.getManualCount());
            Map<String, ApiAssetModels.SecurityCheckItem> byId = new LinkedHashMap<>();
            for (ApiAssetModels.SecurityCheckItem item : report.getChecks()) byId.put(item.getId(), item);
            assertEquals("pass", byId.get("security-schemes").getStatus());
            assertEquals("fail", byId.get("endpoint-auth").getStatus());
            assertEquals(1, byId.get("endpoint-auth").getCount());
            assertEquals("fail", byId.get("sensitive-routes").getStatus());
            assertTrue(byId.get("sensitive-routes").getEvidence().get(0).contains("/actuator/health"));
            assertEquals("fail", byId.get("sensitive-response-fields").getStatus());
            assertTrue(byId.get("sensitive-response-fields").getEvidence().stream().anyMatch(e -> e.contains("apiToken")));
            assertEquals("warn", byId.get("input-validation").getStatus());
            assertTrue(byId.get("input-validation").getEvidence().get(0).contains("/api/demo/unvalidated"));
            assertEquals("pass", byId.get("idempotency").getStatus());
            assertEquals("manual", byId.get("transport-https").getStatus());
        } finally {
            try (Stream<Path> walk = Files.walk(dir)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (Exception ignored) { }
                });
            }
        }
    }

    private ApiAssetProperties baseProps() {
        ApiAssetProperties props = new ApiAssetProperties();
        props.setIncludeSelf(false);
        props.setNamingEnabled(false);
        props.setCacheTtlSeconds(60);
        props.setConnectTimeoutMs(1000);
        props.setReadTimeoutMs(2000);
        props.setHistoryEnabled(false);
        props.setScheduleEnabled(false);
        props.setExposeInternal(true);
        return props;
    }

    private HttpServer startServer(Handler handler) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try {
                handler.handle(exchange);
            } catch (Exception e) {
                respond(exchange, 500, "{\"error\":\"" + e.getClass().getSimpleName() + "\"}");
            }
        });
        server.start();
        servers.add(server);
        return server;
    }

    private static String baseUrl(HttpServer server) {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json;charset=UTF-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    @FunctionalInterface
    private interface Handler {
        void handle(HttpExchange exchange) throws Exception;
    }

    private static String specA() {
        return "{\"openapi\":\"3.1.0\",\"info\":{\"title\":\"服务A\",\"version\":\"1.0.0\"},"
                + "\"paths\":{"
                + "\"/api/a/orders\":{"
                + "\"get\":{\"summary\":\"查订单\",\"tags\":[\"orders\"],\"parameters\":[{\"name\":\"id\",\"in\":\"query\"}],\"responses\":{\"200\":{\"description\":\"ok\"}}},"
                + "\"post\":{\"summary\":\"建订单\",\"tags\":[\"orders\"],\"responses\":{\"200\":{\"description\":\"ok\"}}}},"
                + "\"/api/a/shared\":{\"get\":{\"summary\":\"共享\",\"tags\":[\"common\"],\"responses\":{\"200\":{\"description\":\"ok\"}}}}},"
                + "\"components\":{\"schemas\":{"
                + "\"Order\":{\"title\":\"订单\",\"description\":\"订单模型\",\"x-module\":\"trade\",\"properties\":{\"id\":{\"type\":\"integer\",\"x-businessType\":\"INTEGER\"},\"userId\":{\"type\":\"string\",\"x-refModel\":\"User\"}}},"
                + "\"Shared\":{\"title\":\"共享模型\",\"properties\":{\"x\":{\"type\":\"string\"}}}}},"
                + "\"x-causes\":[{\"subject\":\"CreateOrder\",\"predicate\":\"causes\",\"object\":\"OrderCreated\"}],"
                + "\"x-methods\":[{\"code\":\"A#create\",\"operation\":\"CREATE\",\"idempotent\":false,\"api\":{\"path\":\"/api/a/orders\",\"httpMethod\":\"POST\"}}]}";
    }

    private static String specB() {
        return "{\"openapi\":\"3.1.0\",\"info\":{\"title\":\"服务B\",\"version\":\"2.0.0\"},"
                + "\"paths\":{"
                + "\"/api/b/users\":{\"get\":{\"summary\":\"查用户\",\"tags\":[\"users\"],\"responses\":{\"200\":{\"description\":\"ok\"}}}},"
                + "\"/api/a/shared\":{\"get\":{\"summary\":\"共享2\",\"tags\":[\"common\"],\"responses\":{\"200\":{\"description\":\"ok\"}}}}},"
                + "\"components\":{\"schemas\":{"
                + "\"User\":{\"title\":\"用户\",\"properties\":{\"id\":{\"type\":\"string\"}}},"
                + "\"Shared\":{\"title\":\"共享模型\",\"properties\":{\"y\":{\"type\":\"string\"}}}}}}";
    }
}
