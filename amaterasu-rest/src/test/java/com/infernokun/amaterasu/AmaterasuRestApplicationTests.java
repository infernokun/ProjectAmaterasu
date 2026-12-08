package com.infernokun.amaterasu;

import com.infernokun.amaterasu.config.SchedulingConfig;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.task.TaskSchedulingAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ApplicationContext;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
class AmaterasuRestApplicationTests {
	@Autowired ApplicationContext context;

	@Test
	void contextLoads() {
	}

	@Test
	void scheduledJobsDoNotRunInTestsButDoByDefault() {
		assertThat(context.getBeansOfType(ScheduledAnnotationBeanPostProcessor.class)).isEmpty();
		ApplicationContextRunner runner = new ApplicationContextRunner()
				.withConfiguration(AutoConfigurations.of(TaskSchedulingAutoConfiguration.class))
				.withUserConfiguration(SchedulingConfig.class);
		runner.run(app -> assertThat(app).hasSingleBean(ScheduledAnnotationBeanPostProcessor.class));
		runner.withPropertyValues("amaterasu.scheduling.enabled=false")
				.run(app -> assertThat(app).doesNotHaveBean(ScheduledAnnotationBeanPostProcessor.class));
	}
}
