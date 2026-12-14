package com.sparta.video;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

@Import(TestcontainersConfiguration.class)
@SpringBootTest
class VideoServiceApplicationTests {

	@Test
	void contextLoads() {
	}

}
