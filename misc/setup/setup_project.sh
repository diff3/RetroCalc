#!/bin/bash
set -e

PROJECT_NAME="TilemEmu"
PACKAGE_NAME="com.example.tilem"
KOTLIN_VERSION="1.9.0"
GRADLE_VERSION="8.8"
AGP_VERSION="8.4.0"
MIN_SDK=21
TARGET_SDK=34
NDK_PATH="${ANDROID_NDK_HOME:-/opt/android-sdk/ndk/26.1.10909125}"

echo "📦 Skapar projektstruktur..."

mkdir -p $PROJECT_NAME/app/src/main/java/com/example/tilem
mkdir -p $PROJECT_NAME/app/src/main/res/layout
mkdir -p $PROJECT_NAME/app/src/main/cpp
mkdir -p $PROJECT_NAME/gradle/wrapper

echo "🧠 Skapar settings.gradle.kts..."
cat > $PROJECT_NAME/settings.gradle.kts <<EOF
rootProject.name = "$PROJECT_NAME"
include(":app")
EOF

echo "🧠 Skapar build.gradle.kts..."
cat > $PROJECT_NAME/build.gradle.kts <<EOF
// Root build file
plugins {
    kotlin("android") version "$KOTLIN_VERSION" apply false
    id("com.android.application") version "$AGP_VERSION" apply false
}
EOF

echo "🧠 Skapar gradle.properties..."
cat > $PROJECT_NAME/gradle.properties <<EOF
org.gradle.jvmargs=-Xmx2048m
android.useAndroidX=true
kotlin.code.style=official
EOF

echo "🧠 Skapar wrapper-properties..."
cat > $PROJECT_NAME/gradle/wrapper/gradle-wrapper.properties <<EOF
distributionBase=GRADLE_USER_HOME
distributionPath=wrapper/dists
distributionUrl=https\://services.gradle.org/distributions/gradle-$GRADLE_VERSION-bin.zip
zipStoreBase=GRADLE_USER_HOME
zipStorePath=wrapper/dists
EOF

echo "🧠 Laddar ner Gradle Wrapper..."
cd $PROJECT_NAME
gradle wrapper --gradle-version $GRADLE_VERSION

echo "📄 Skapar app/build.gradle.kts..."
cat > app/build.gradle.kts <<EOF
plugins {
    id("com.android.application")
    kotlin("android")
}

android {
    namespace = "$PACKAGE_NAME"
    compileSdk = $TARGET_SDK

    defaultConfig {
        applicationId = "$PACKAGE_NAME"
        minSdk = $MIN_SDK
        targetSdk = $TARGET_SDK
        versionCode = 1
        versionName = "1.0"
        externalNativeBuild {
            cmake {
                cppFlags += "-std=c11"
            }
        }
        ndk {
            abiFilters += listOf("armeabi-v7a", "arm64-v8a")
        }
    }

    buildTypes {
        getByName("debug") {
            isMinifyEnabled = false
        }
    }

    externalNativeBuild {
        cmake {
            path = file("CMakeLists.txt")
        }
    }

    buildFeatures {
        viewBinding = true
    }
}

dependencies {
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("com.google.android.material:material:1.11.0")
}
EOF

echo "📄 Skapar AndroidManifest.xml..."
cat > app/src/main/AndroidManifest.xml <<EOF
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    package="$PACKAGE_NAME">
    <application android:label="TilemEmu">
        <activity android:name=".MainActivity"
                  android:exported="true">
            <intent-filter>
                <action android:name="android.intent.action.MAIN"/>
                <category android:name="android.intent.category.LAUNCHER"/>
            </intent-filter>
        </activity>
    </application>
</manifest>
EOF

echo "📄 Skapar MainActivity.kt..."
cat > app/src/main/java/com/example/tilem/MainActivity.kt <<EOF
package $PACKAGE_NAME

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // setContentView will be added later
    }

    companion object {
        init {
            System.loadLibrary("tilem_core")
        }
    }
}
EOF

echo "📄 Skapar CMakeLists.txt..."
cat > app/CMakeLists.txt <<EOF
cmake_minimum_required(VERSION 3.22.1)
project(tilem_core)

add_library(tilem_core SHARED
    ../tilem_src/emu/audio.c
    ../tilem_src/emu/flash.c
    ../tilem_src/emu/grayimage.c
    ../tilem_src/emu/keypad.c
    ../tilem_src/emu/rom.c
    ../tilem_src/emu/z80.c
    ../tilem_src/emu/calcs.c
    ../tilem_src/emu/cert.c
    ../tilem_src/emu/link.c
    ../tilem_src/emu/timers.c
    ../tilem_src/emu/state.c
)

target_include_directories(tilem_core PRIVATE ../tilem_src/emu)
EOF

echo "✅ Klar. Kör nu:"
echo "  cd $PROJECT_NAME"
echo "  ./gradlew assembleDebug"
