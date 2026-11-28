plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.watchvideo.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.watchvideo.app"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
    }

    // 업데이트 설치가 되도록 항상 같은 키로 서명 (개인용 앱)
    signingConfigs {
        create("shared") {
            storeFile = file("watchvideo.keystore")
            storePassword = "watchvideo"
            keyAlias = "watchvideo"
            keyPassword = "watchvideo"
        }
    }
    buildTypes {
        getByName("release") {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("shared")
        }
        getByName("debug") {
            signingConfig = signingConfigs.getByName("shared")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    lint { checkReleaseBuilds = false }
    packaging {
        resources.excludes += setOf("META-INF/versions/9/OSGI-INF/MANIFEST.MF", "META-INF/DEPENDENCIES")
    }
    // PC 조작 화면(host/remote_host/web)을 앱에도 넣어서 중계 서버로 열 때 사용
    sourceSets.getByName("main").assets.srcDir(layout.buildDirectory.dir("generated/pcweb"))
}

val copyPcWeb by tasks.registering(Copy::class) {
    from(rootProject.file("../host/remote_host/web"))
    into(layout.buildDirectory.dir("generated/pcweb/pc"))
}
tasks.named("preBuild") { dependsOn(copyPcWeb) }

dependencies {
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.nanohttpd:nanohttpd-websocket:2.3.1")
    implementation("org.bouncycastle:bcpkix-jdk18on:1.78.1")
}
