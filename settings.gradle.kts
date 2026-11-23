pluginManagement {
    repositories {
        // plugins {} 块解析插件与传递依赖只走这里，与 build.gradle.kts 的 repositories 互不相通。
        // 国内镜像优先，避免直连 plugins.gradle.org / repo.maven.apache.org 时被 429 限流。
        maven("https://maven.aliyun.com/repository/gradle-plugin")
        maven("https://maven.aliyun.com/repository/central")
        maven("https://maven.aliyun.com/repository/public")
        maven("https://mirrors.huaweicloud.com/repository/maven/")
        gradlePluginPortal()
        mavenCentral()
    }
}

rootProject.name = "ShopMall"
pluginManagement {
    repositories {
        maven("https://maven.aliyun.com/repository/gradle-plugin")
        maven("https://maven.aliyun.com/repository/public")
        maven("https://mirrors.huaweicloud.com/repository/maven/")
        maven("https://mirrors.cloud.tencent.com/maven/")
        gradlePluginPortal()
    }
}