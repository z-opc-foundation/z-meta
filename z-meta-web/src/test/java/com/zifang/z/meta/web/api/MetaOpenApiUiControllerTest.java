package com.zifang.z.meta.web.api;

import com.zifang.z.meta.openapi.web.MetaOpenApiUiController;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 自研 OpenAPI 文档 UI 的 HTTP 级自守卫：页面、脚本、样式、引导配置均可直出。
 */
class MetaOpenApiUiControllerTest {

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.standaloneSetup(new MetaOpenApiUiController()).build();
    }

    @Test
    @DisplayName("GET /api/meta/openapi-ui/ 返回自研 UI 页面")
    void indexServed() throws Exception {
        mockMvc.perform(get("/api/meta/openapi-ui/"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith("text/html"))
                .andExpect(content().string(containsString("app.js")))
                .andExpect(content().string(containsString("app.css")));
    }

    @Test
    @DisplayName("GET /api/meta/openapi-ui/app.js 与 app.css 可访问")
    void assetsServed() throws Exception {
        mockMvc.perform(get("/api/meta/openapi-ui/app.js"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith("application/javascript"))
                .andExpect(content().string(containsString("OpenAPI")));
        mockMvc.perform(get("/api/meta/openapi-ui/app.css"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith("text/css"));
    }

    @Test
    @DisplayName("GET /api/meta/openapi-ui/config 返回默认 spec 地址与标题")
    void configExposesSpecUrl() throws Exception {
        mockMvc.perform(get("/api/meta/openapi-ui/config"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.specUrl").value("/api/meta/openapi.json"))
                .andExpect(jsonPath("$.data.title").isString())
                .andExpect(jsonPath("$.data.uiBase").value("/api/meta/openapi-ui"));
    }
}
