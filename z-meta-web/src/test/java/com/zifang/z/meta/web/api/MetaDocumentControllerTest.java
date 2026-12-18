package com.zifang.z.meta.web.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zifang.z.meta.core.collector.ApiContractCollector;
import com.zifang.z.meta.core.collector.BizModelCollector;
import com.zifang.z.meta.core.openapi.OpenApiDocumentGenerator;
import com.zifang.z.meta.openapi.web.MetaDocumentController;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 元数据文档出口的 HTTP 级自守卫：路由通不通、出的 JSON 对不对。
 *
 * <p>用 standaloneSetup 而不是整套 Spring 上下文 —— 这三个端点不碰数据库，
 * 起整个上下文反而会引出数据源装配问题，测的就不是被测物了。</p>
 */
class MetaDocumentControllerTest {

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        BizModelCollector modelCollector = new BizModelCollector();
        modelCollector.collect();
        ApiContractCollector apiCollector = new ApiContractCollector();
        apiCollector.collect();
        OpenApiDocumentGenerator generator = new OpenApiDocumentGenerator(modelCollector, apiCollector);

        MetaDocumentController controller = new MetaDocumentController();
        ReflectionTestUtils.setField(controller, "openApiGenerator", generator);
        ReflectionTestUtils.setField(controller, "modelCollector", modelCollector);
        ReflectionTestUtils.setField(controller, "apiCollector", apiCollector);

        mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    @Test
    @DisplayName("GET /api/meta/openapi.json 直出文档本体，不带 Result 信封")
    void openApiJsonIsServedRaw() throws Exception {
        // 文档对象数超过 json-smart 2.4.9 的全局深度阈值（JsonPath 默认 provider 会误报
        // "Malicious payload"），这里用 Jackson 直接解析响应体做断言。
        MvcResult result = mockMvc.perform(get("/api/meta/openapi.json"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode doc = new ObjectMapper().readTree(result.getResponse().getContentAsString());
        assertEquals("3.1.0", doc.path("openapi").asText());
        assertEquals("z-meta 元数据 API", doc.path("info").path("title").asText());
        assertTrue(doc.path("paths").isObject());
        assertTrue(doc.path("components").path("schemas").isObject());
        assertTrue(doc.path("x-causes").isArray());
    }

    @Test
    @DisplayName("GET /api/meta/causes 走 Result 信封")
    void causesUseResultEnvelope() throws Exception {
        mockMvc.perform(get("/api/meta/causes"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data").isArray());
    }

    @Test
    @DisplayName("GET /api/meta/methods 走 Result 信封")
    void methodsUseResultEnvelope() throws Exception {
        mockMvc.perform(get("/api/meta/methods"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data").isArray());
    }
}
