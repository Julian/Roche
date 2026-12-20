import com.android.build.api.dsl.ManagedVirtualDevice

plugins {
    alias(libs.plugins.android.test)
    alias(libs.plugins.baselineprofile)
}

android {
    namespace = "com.grayvines.roche.baselineprofile"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        minSdk = 37
        targetSdk = 37
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    targetProjectPath = ":app"

    testOptions {
        managedDevices {
            localDevices {
                create("pixel10ProApi37Aosp") {
                    device = "Pixel 10 Pro"
                    apiLevel = 37
                    systemImageSource = "aosp"
                    // Google only publishes 4 KB AOSP system images for API 37.
                    pageAlignment = ManagedVirtualDevice.PageAlignment.FORCE_4KB_PAGES
                    testedAbi = "x86_64"
                }
            }
        }
    }
}

baselineProfile {
    managedDevices += "pixel10ProApi37Aosp"
    useConnectedDevices = false
}

kotlin { compilerOptions { allWarningsAsErrors = true } }

dependencies {
    implementation(libs.androidx.test.ext.junit)
    implementation(libs.androidx.test.runner)
    implementation(libs.androidx.test.uiautomator)
    implementation(libs.androidx.benchmark.macro.junit4)
}
