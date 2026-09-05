plugins {
    id("com.android.application") version "8.11.1"
    kotlin("android") version "1.9.24"
}

android {
    namespace = "com.retrocalc.app"
    compileSdk = 33

   
lint {
    baseline = file("lint-baseline.xml")
}



    defaultConfig {
        applicationId = "com.retrocalc.app"
        minSdk = 21
        targetSdk = 33
        versionCode = 2
        versionName = "1.2"

        externalNativeBuild {
            cmake {
                cppFlags += ""
            }
        }



     ndk {
             abiFilters += listOf("arm64-v8a", "x86", "x86_64")
        } 
 }
        splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "x86", "x86_64")
            isUniversalApk = true
        }
        }
   
tasks.register("copySoToJniLibs") {
    val abiList = listOf("arm64-v8a", "x86", "x86_64")
    val buildDir = layout.buildDirectory.get().asFile
    val variant = "655ex626" // <- just nu hårdkodad

    doFirst {
        delete("src/main/jniLibs")
        abiList.forEach { abi ->
            val soFile = File(buildDir, "intermediates/cxx/Debug/$variant/obj/$abi/libretrocalc.so")
            if (soFile.exists()) {
                copy {
                    from(soFile)
                    into("src/main/jniLibs/$abi")
                }
                println("Copied $abi → jniLibs/$abi")
            } else {
                println("SKIPPED $abi: no .so file found")
            }
        }
    }
}

tasks.whenTaskAdded {
    if (name == "externalNativeBuildDebug") {
        finalizedBy("copySoToJniLibs")
    }
}
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // Lägg till detta block
    kotlinOptions {
        jvmTarget = "17"
    }

    buildTypes {
        getByName("release") {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    externalNativeBuild {
        cmake {
            path = file("CMakeLists.txt")
            version = "3.22.1"
        }
    }

    // sourceSets["main"].jniLibs.srcDirs("src/main/jniLibs")
    buildFeatures {
        viewBinding = true
    }

    
}

dependencies {
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("com.google.android.material:material:1.9.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.preference:preference-ktx:1.2.1")
    }
