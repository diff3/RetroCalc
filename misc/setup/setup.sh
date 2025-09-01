#!/bin/bash

set -e

APP_NAME="TilemApp"
PACKAGE_NAME="com.example.tilem"
GRADLE_VERSION="9.0"
AGP_VERSION="8.3.0"
KOTLIN_VERSION="1.9.22"
ANDROID_SDK_PATH="/opt/android-sdk"
TILEM_SRC_ZIP="tilem-code-r809-trunk.zip"

echo "📦 Skapar projektstruktur..."
mkdir -p $APP_NAME/app/src/main/{java/${PACKAGE_NAME//.//},cpp,res,assets}
cd $APP_NAME

echo "🧠 Skapar settings.gradle"
cat <<EOF > settings.gradle
rootProject.name = "$APP_NAME"
include ':app'
EOF

echo "🧠 Skapar gradle.properties"
cat <<EOF > gradle.properties
android.useAndroidX=true
kotlin.code.style=official
android.defaults.buildfeatures.buildconfig=true
android.ndk.suppressMinSdkVersionError=21
EOF

echo "📦 Skapar gradle wrapper..."
gradle wrapper --gradle-version $GRADLE_VERSION

echo "🧠 Skapar build.gradle (root)"
cat <<EOF > build.gradle
// tom root build
EOF

echo "🧠 Skapar app/build.gradle"
mkdir -p app
cat <<EOF > app/build.gradle
plugins {
    id 'com.android.application'
    id 'org.jetbrains.kotlin.android'
}

android {
    namespace '$PACKAGE_NAME'
    compileSdk = 34

    defaultConfig {
        applicationId "$PACKAGE_NAME"
        minSdk = 21
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
        externalNativeBuild {
            cmake {
                cppFlags ""
            }
        }
    }

    buildTypes {
        release {
            minifyEnabled false
        }
    }

    buildFeatures {
        viewBinding true
    }

    externalNativeBuild {
        cmake {
            path "CMakeLists.txt"
        }
    }

    ndkVersion "26.1.10909125"
}

dependencies {
    implementation "androidx.core:core-ktx:1.12.0"
    implementation "androidx.appcompat:appcompat:1.6.1"
    implementation "com.google.android.material:material:1.11.0"
}
EOF

echo "🧠 Skapar app/src/main/AndroidManifest.xml"
cat <<EOF > app/src/main/AndroidManifest.xml
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    package="$PACKAGE_NAME">

    <application
        android:allowBackup="true"
        android:label="Tilem"
        android:theme="@style/Theme.AppCompat.Light.DarkActionBar">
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

echo "🧠 Skapar app/src/main/java/MainActivity.kt"
cat <<EOF > app/src/main/java/${PACKAGE_NAME//.//}/MainActivity.kt
package $PACKAGE_NAME

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        System.loadLibrary("tilem_core")
    }
}
EOF

echo "🧠 Skapar CMakeLists.txt"
cat <<EOF > CMakeLists.txt
cmake_minimum_required(VERSION 3.22.1)
project(tilem_core)

add_library(tilem_core SHARED
    app/src/main/cpp/native-lib.cpp
)

find_library(log-lib log)

target_link_libraries(tilem_core
    \${log-lib}
)
EOF

echo "🧠 Skapar placeholder native-lib.cpp"
cat <<EOF > app/src/main/cpp/native-lib.cpp
#include <jni.h>
extern "C"
jint JNI_OnLoad(JavaVM* vm, void*) {
    return JNI_VERSION_1_6;
}
EOF

echo "📦 Extraherar Tilem-källkod..."
unzip -q ../$TILEM_SRC_ZIP -d app/src/main/cpp/tilem_src

echo "✅ Färdigt."
echo "📂 Gå till '$APP_NAME' och kör: ./gradlew assembleDebug"

