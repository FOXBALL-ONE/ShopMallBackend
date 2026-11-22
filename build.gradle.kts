import java.lang.classfile.ClassFile
import java.lang.classfile.ClassTransform
import java.lang.classfile.MethodModel
import java.security.MessageDigest
import java.util.HexFormat
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

plugins {
    kotlin("jvm") version "2.3.21"
    kotlin("plugin.spring") version "2.3.21"
    id("org.springframework.boot") version "4.1.0"
    id("io.spring.dependency-management") version "1.1.7"
    kotlin("plugin.jpa") version "2.3.21"
    kotlin("plugin.lombok") version "2.3.21"
}

group = "top.foxball"
description = "ShopMall"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

repositories {
    maven("https://maven.aliyun.com/repository/central")
    maven("https://maven.aliyun.com/repository/public")
    maven("https://maven.aliyun.com/repository/gradle-plugin")
    maven("https://maven.aliyun.com/repository/apache-snapshots")
    maven("https://mirrors.huaweicloud.com/repository/maven/")
    maven("https://mirrors.cloud.tencent.com/maven/")
    mavenCentral()
}

val alipaySdkVersion = "4.40.630.ALL"
val alipaySdkSource = configurations.dependencyScope("alipaySdkSource")
val alipaySdkUpstream = configurations.resolvable("alipaySdkUpstream") {
    extendsFrom(alipaySdkSource.get())
    isTransitive = false
}
val patchAlipaySdk by tasks.registering {
    description = "Remove the audited Alipay ALL SDK initializer that clears JVM certpath restrictions"
    inputs.files(alipaySdkUpstream)
    val patchedJar = layout.buildDirectory.file("alipay-sdk/alipay-sdk-java-$alipaySdkVersion-patched.jar")
    outputs.file(patchedJar)
    doLast {
        val upstream = alipaySdkUpstream.get().singleFile
        val digest = MessageDigest.getInstance("SHA-256").digest(upstream.readBytes())
        check(HexFormat.of().formatHex(digest) == "a1eabcb98ba814690a8aaa06a39a378fe37962748bef3f93fd6d03102cb96999") {
            "Alipay SDK changed. Audit AbstractAlipayClient before updating the pinned digest."
        }
        val destination = patchedJar.get().asFile
        destination.parentFile.mkdirs()
        val clientClass = "com/alipay/api/AbstractAlipayClient.class"
        ZipFile(upstream).use { input ->
            val classFile = ClassFile.of()
            val client = input.getInputStream(requireNotNull(input.getEntry(clientClass))).use {
                classFile.parse(it.readBytes())
            }
            check(client.methods().count { it.methodName().stringValue() == "<clinit>" } == 1)
            val patched = classFile.transformClass(client, ClassTransform.dropping {
                it is MethodModel && it.methodName().stringValue() == "<clinit>"
            })
            ZipOutputStream(destination.outputStream().buffered()).use { output ->
                for (entry in input.entries()) {
                    output.putNextEntry(ZipEntry(entry.name).apply { time = 0 })
                    if (entry.name == clientClass) {
                        output.write(patched)
                    } else {
                        input.getInputStream(entry).use { it.copyTo(output) }
                    }
                    output.closeEntry()
                }
            }
        }
    }
}

dependencies {
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("org.springframework.boot:spring-boot-starter-data-jpa")
    implementation("org.springframework.boot:spring-boot-starter-data-redis")
    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    implementation("org.springframework.boot:spring-boot-starter-mail")
    implementation("org.springframework.boot:spring-boot-starter-security")
    implementation("org.springframework.boot:spring-boot-starter-validation")
    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    implementation("org.flywaydb:flyway-core")
    // Spring Boot 4 将 Flyway 自动配置拆到独立模块；缺它则启动时不会执行迁移（表结构交给 Flyway 管理的前提）。
    implementation("org.springframework.boot:spring-boot-flyway")
    implementation("org.jetbrains.kotlin:kotlin-reflect")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-reactor")
    implementation("org.bouncycastle:bcprov-jdk18on:1.85")
    implementation("tools.jackson.module:jackson-module-kotlin")
    implementation("com.stripe:stripe-java:33.1.1")
    add(alipaySdkSource.name, "com.alipay.sdk:alipay-sdk-java:$alipaySdkVersion")
    implementation(files(patchAlipaySdk))
    runtimeOnly("commons-logging:commons-logging:1.3.6")
    runtimeOnly("com.alibaba:fastjson:1.2.83_noneautotype")
    runtimeOnly("org.dom4j:dom4j:2.0.3")
    runtimeOnly("com.squareup.okhttp3:okhttp:4.12.0")
    compileOnly("org.projectlombok:lombok")
    developmentOnly("org.springframework.boot:spring-boot-devtools")
    runtimeOnly("org.postgresql:postgresql")
    runtimeOnly("org.flywaydb:flyway-database-postgresql")
    annotationProcessor("org.projectlombok:lombok")
    testImplementation("org.springframework.boot:spring-boot-starter-actuator-test")
    testImplementation("org.springframework.boot:spring-boot-starter-data-jpa-test")
    testImplementation("org.springframework.boot:spring-boot-starter-data-redis-test")
    testImplementation("org.springframework.boot:spring-boot-starter-jdbc-test")
    testImplementation("org.springframework.boot:spring-boot-starter-mail-test")
    testImplementation("org.springframework.boot:spring-boot-starter-security-test")
    testImplementation("org.springframework.boot:spring-boot-starter-webmvc-test")
    testImplementation("org.jetbrains.kotlin:kotlin-test-junit5")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test")
    testImplementation(platform("org.testcontainers:testcontainers-bom:2.0.5"))
    testImplementation("org.testcontainers:testcontainers-junit-jupiter")
    testImplementation("org.testcontainers:testcontainers-postgresql")
    testRuntimeOnly("com.h2database:h2")
    testCompileOnly("org.projectlombok:lombok")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    testAnnotationProcessor("org.projectlombok:lombok")
    testImplementation(kotlin("test"))
}

kotlin {
    compilerOptions {
        freeCompilerArgs.addAll("-Xjsr305=strict", "-Xannotation-default-target=param-property")
    }
}

allOpen {
    annotation("jakarta.persistence.Entity")
    annotation("jakarta.persistence.MappedSuperclass")
    annotation("jakarta.persistence.Embeddable")
}

tasks.withType<Test> {
    useJUnitPlatform()
}
