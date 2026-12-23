package com.firesafe.backend;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

// Another test context may be waiting for the same queue, so this one must not take its messages.
@SpringBootTest(properties = "spring.rabbitmq.listener.simple.auto-startup=false")
class BackendApplicationTests extends RealServices {

	@Test
	void contextLoads() {
	}

}
