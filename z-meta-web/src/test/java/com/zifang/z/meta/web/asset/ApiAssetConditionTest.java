package com.zifang.z.meta.web.asset;

import com.zifang.z.meta.web.api.ApiAssetController;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

class ApiAssetConditionTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(ApiAssetProperties.class, ApiAssetService.class, ApiAssetController.class);

    @Test
    @DisplayName("z.meta.assets.enabled=false 时不装配资产服务与控制器")
    void disabledByProperty() {
        runner.withPropertyValues("z.meta.assets.enabled=false")
                .run(context -> {
                    assertThat(context).doesNotHaveBean(ApiAssetService.class);
                    assertThat(context).doesNotHaveBean(ApiAssetController.class);
                });
    }

    @Test
    @DisplayName("默认启用资产服务与控制器")
    void enabledByDefault() {
        runner.run(context -> {
            assertThat(context).hasSingleBean(ApiAssetService.class);
            assertThat(context).hasSingleBean(ApiAssetController.class);
        });
    }
}
