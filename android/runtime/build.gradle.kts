plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.wanshuang.runtime"
    compileSdk = 35
    ndkVersion = "25.2.9519653"

    defaultConfig {
        minSdk = 26
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }

    kotlinOptions {
        jvmTarget = "1.8"
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
            pickFirsts += "**/libbytehook.so"
        }
    }
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    // JRE 资源包（tar.xz）解包
    implementation(files("../app/libs/xz-1.10-android.jar"))
    implementation("org.apache.commons:commons-compress:1.26.2")
    // 运行层原生库依赖的 inline hook 框架（提供同名 native 的 Java 伴生类）
    implementation("com.bytedance:bytehook:1.0.9")
}
