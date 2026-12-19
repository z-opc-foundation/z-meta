package com.zifang.z.meta.starter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.util.ClassUtils;

import javax.sql.DataSource;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 瘦 starter 自守卫：只引 z-meta-starter（无 z-meta-core / z-meta-web / 数据源 / CTC / knife4j），
 * 上下文必须能启动，并同时暴露自研 OpenAPI 文档、Try it out UI 与仓库自述端点。
 */
@SpringBootTest(classes = ZMetaStarterAutoConfigurationTest.TestApp.class,
        properties = "spring.application.name=z-meta-starter-thin-test")
@AutoConfigureMockMvc
class ZMetaStarterAutoConfigurationTest {

    private static final ClassLoader CL = ZMetaStarterAutoConfigurationTest.class.getClassLoader();

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ApplicationContext context;

    @Test
    @DisplayName("纯 starter 不要求也不创建任何 DataSource")
    void noDataSourceRequired() {
        assertTrue(context.getBeansOfType(DataSource.class).isEmpty(),
                "瘦 starter 不应创建 DataSource bean");
        assertTrue(context.getBeanNamesForType(DataSource.class).length == 0);
    }

    @Test
    @DisplayName("瘦 starter 类路径不含 z-meta-core DB 实体 / CTC / knife4j / springdoc")
    void noDbCtcOrKnife4jOnClasspath() {
        assertFalse(ClassUtils.isPresent("com.zifang.z.meta.core.domain.entity.ZTenantDO", CL),
                "瘦 starter 不应依赖 z-meta-core");
        assertFalse(ClassUtils.isPresent("com.zifang.z.meta.web.config.ZMetaAutoConfiguration", CL),
                "瘦 starter 不应依赖 z-meta-web");
        assertFalse(ClassUtils.isPresent("com.zifang.ctc.common.spi.site.SiteInitProvider", CL),
                "瘦 starter 不应依赖 z-ctc-common");
        assertFalse(ClassUtils.isPresent("com.github.xiaoymin.knife4j.spring.configuration.Knife4jAutoConfiguration", CL),
                "瘦 starter 不应依赖 knife4j");
        assertFalse(ClassUtils.isPresent("org.springdoc.core.SpringDocConfiguration", CL),
                "瘦 starter 不应依赖 springdoc");
    }

    @Test
    @DisplayName("自动装配自研 OpenAPI 文档：GET /api/meta/openapi.json")
    void openApiJsonServed() throws Exception {
        MvcResult result = mockMvc.perform(get("/api/meta/openapi.json"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode doc = new ObjectMapper().readTree(result.getResponse().getContentAsString());
        assertEquals("3.1.0", doc.path("openapi").asText());
        assertTrue(doc.path("paths").isObject());
        assertTrue(doc.path("paths").has("/api/meta/repo/info"),
                "自研 OpenAPI 文档应采到本 starter 暴露的仓库自述端点");
        assertTrue(doc.path("components").path("schemas").isObject());
    }

    @Test
    @DisplayName("自动装配 Try it out UI：GET /api/meta/openapi-ui/**")
    void openApiUiServed() throws Exception {
        mockMvc.perform(get("/api/meta/openapi-ui/"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith("text/html"))
                .andExpect(content().string(containsString("app.js")));
        mockMvc.perform(get("/api/meta/openapi-ui/app.js"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith("application/javascript"));
        mockMvc.perform(get("/api/meta/openapi-ui/config"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.specUrl").value("/api/meta/openapi.json"));
    }

    @Test
    @DisplayName("仓库自述端点仍可用：GET /api/meta/repo/**")
    void repoSelfEndpointsStillServed() throws Exception {
        mockMvc.perform(get("/api/meta/repo/info"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.application").value("z-meta-starter-thin-test"));
        mockMvc.perform(get("/api/meta/repo/apis"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.path=='/api/meta/repo/info')]").isNotEmpty());
        mockMvc.perform(get("/api/meta/repo/models")).andExpect(status().isOk());
        mockMvc.perform(get("/api/meta/repo/methods")).andExpect(status().isOk());
    }

    @Test
    @DisplayName("未配置 z.repo.package 时采集器退回默认 com.zifang 前缀")
    void collectorDefaultsToComZifang() {
        assertEquals("com.zifang",
                context.getBean(com.zifang.z.meta.core.collector.BizModelCollector.class).getScanPackage());
        assertEquals("com.zifang",
                context.getBean(com.zifang.z.meta.core.collector.ApiContractCollector.class).getScanPackage());
    }

    @SpringBootApplication
    static class TestApp {
    }
}
