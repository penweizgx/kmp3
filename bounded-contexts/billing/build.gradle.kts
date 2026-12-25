plugins {
    kotlin("plugin.noarg")
    kotlin("plugin.spring")
}

noArg {
    annotation("jakarta.persistence.Entity")
}

dependencies {
    api(project(":bounded-contexts:_contracts"))
    implementation(project(":platform:platform-domain"))
    implementation(project(":platform:platform-outbox"))
    implementation(project(":platform:platform-persistence"))
    implementation(project(":platform:platform-web"))
    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    implementation("org.springframework.security:spring-security-core")
    implementation("org.springframework.boot:spring-boot-starter-data-jpa")
    implementation("org.springframework.boot:spring-boot-autoconfigure")
    implementation("tools.jackson.module:jackson-module-kotlin")
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation(project(":platform:platform-test-support"))
    testRuntimeOnly("com.mysql:mysql-connector-j")
}

kotlin {
    compilerOptions {
        freeCompilerArgs.addAll("-Xjsr305=strict", "-Xannotation-default-target=param-property")
    }
}
