plugins {
	java
	id("org.springframework.boot") version "4.0.10"
	id("io.spring.dependency-management") version "1.1.7"
}

group = "com.sparta"
version = "0.0.1-SNAPSHOT"
description = "SPARTA worker service"

java {
	toolchain {
		languageVersion = JavaLanguageVersion.of(25)
	}
}

repositories {
	mavenCentral()
}

extra["springCloudAwsVersion"] = "4.0.2"

dependencies {
	implementation("io.awspring.cloud:spring-cloud-aws-starter-sqs")
	implementation("io.awspring.cloud:spring-cloud-aws-starter-s3")
	implementation("org.springframework.boot:spring-boot-starter-actuator")
	implementation("org.springframework.boot:spring-boot-starter-validation")
	implementation("org.springframework.boot:spring-boot-starter-webmvc")
	annotationProcessor("org.springframework.boot:spring-boot-configuration-processor")
	testImplementation("org.springframework.boot:spring-boot-starter-actuator-test")
	testImplementation("org.springframework.boot:spring-boot-starter-validation-test")
	testImplementation("org.springframework.boot:spring-boot-starter-webmvc-test")
	testImplementation("org.springframework.boot:spring-boot-testcontainers")
	testImplementation("org.testcontainers:testcontainers-junit-jupiter")
	testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

dependencyManagement {
	imports {
		mavenBom("io.awspring.cloud:spring-cloud-aws-dependencies:${property("springCloudAwsVersion")}")
	}
}

tasks.withType<Test> {
	useJUnitPlatform()
}
