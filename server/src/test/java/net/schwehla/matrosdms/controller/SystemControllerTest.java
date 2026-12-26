/*
 * Copyright (c) 2026 Matrosdms
 * This program is dual-licensed under:
 * GNU Affero General Public License (AGPL v3) - Open Source, Copyleft.
 * Commercial License - Proprietary, Closed Source.
 * See the LICENSE file for full details.
 */
package net.schwehla.matrosdms.controller;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Properties;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.boot.info.BuildProperties;
import org.springframework.test.util.ReflectionTestUtils;

/** The version the About page and the login screen show comes from the Maven build. */
class SystemControllerTest {

	private static SystemController controller(BuildProperties build) {
		DefaultListableBeanFactory beans = new DefaultListableBeanFactory();
		if (build != null) {
			beans.registerSingleton("buildProperties", build);
		}
		SystemController controller = new SystemController();
		ReflectionTestUtils.setField(controller, "buildProperties", beans.getBeanProvider(BuildProperties.class));
		ReflectionTestUtils.setField(controller, "repositoryPath", "d:/repository/schwehla-household");
		return controller;
	}

	@Test
	void reportsTheBuiltVersion() {
		Properties p = new Properties();
		p.setProperty("version", "1.5.1");
		assertThat(controller(new BuildProperties(p)).getVersion().getBody().getVersion()).isEqualTo("1.5.1");
	}

	@Test
	void withoutBuildInfoItSaysDev() {
		assertThat(controller(null).getVersion().getBody().getVersion()).isEqualTo("dev");
	}
}
