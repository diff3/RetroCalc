📱 TilemEmu – TI-83 Emulator för Android

Ett Android-projekt som portar Tilem-kärnan (TI-83-emulatorn) via JNI till Android, med målet att kunna köra en verklig ROM-fil direkt på mobil eller emulator.

```bash
TilemEmu/
├── app/
│   ├── src/main/
│   │   ├── cpp/                # C/C++ JNI + Tilem core
│   │   ├── assets/ti83.rom     # Din extraherade ROM-fil
│   │   ├── java/com/...        # MainActivity med JNI-anrop
│   │   └── jniLibs/            # .so-filer kopieras hit
├── CMakeLists.txt              # Bygger native libtilememu.so
├── build.gradle.kts            # Gradle-konfig
└── README.md                   
```

🧪 Bygga & köra projektet

🔁 Kommandon att köra efter varje native build:
```bash
./gradlew copySoToJniLibs     # Kopierar .so-filer till rätt plats
./gradlew clean               # Rensar tidigare bygg
./gradlew installDebug        # Installerar på emulator eller enhet
``` 

🎯 Mål med projektet
	•	✅ Kompilera Tilem-emulatorkod som .so via CMake
	•	✅ Ladda TI-83 ROM från assets/ i Kotlin
	•	✅ Validera ROM via JNI (native-lib.cpp)
	•	🕒 Nästa steg: starta emulatorn och kommunicera via fler JNI-anrop


📂 Viktiga filer

| Fil                                 | Syfte                                                |
|-------------------------------------|-------------------------------------------------------|
| `app/src/main/cpp/native-lib.cpp`   | JNI-anrop + koppling till Tilem emulatorn            |
| `app/src/main/cpp/tilem/emu/*.c`    | Tilems emulator-kärna i C (utan GUI)                 |
| `app/src/main/assets/ti83.rom`      | Din extraherade TI-83 ROM-fil                        |
| `app/src/main/java/...MainActivity.kt` | Android-UI och JNI-bindning i Kotlin             |
| `CMakeLists.txt`                    | Bygger `libtilememu.so` med CMake                    |
| `build.gradle.kts`                 | Gradle-konfiguration för Android och NDK             |
| `src/main/jniLibs/<abi>/libtilememu.so` | ABI-specifik .so-fil som laddas av Android runtime |



💡 Tips vid problem
	•	Använd Android Emulator med ABI x86_64
	•	Se till att libtilememu.so finns i src/main/jniLibs/x86_64/
	•	Se loggar med:
	*   logcat -c är för att rensa loggen
    ```bash
    adb logcat | grep TilemJNI
    adb logcat | grep ROM
	adb logcat -c 
    adb logcat | grep TilemJNI > ../tilem.log
	adb shell
	adb shell run-as com.example.tilem ls -lah files/state.sav
    ```
•	Om Run/Debug är grå: verifiera att rätt .so finns för emulatorns ABI