package com.sparta.engagement;

import org.springframework.boot.SpringApplication;

public class TestEngagementServiceApplication {

	public static void main(String[] args) {
		SpringApplication.from(EngagementServiceApplication::main).with(TestcontainersConfiguration.class).run(args);
	}

}
