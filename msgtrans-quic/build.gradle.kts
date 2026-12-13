plugins { kotlin("multiplatform") }

// Its own version line, starting at 0.1.0 (the root sets msgtrans's).
version = "0.2.1"

// msgtrans over QUIC: a separate artifact because it brings com.netonstream:quic and OpenSSL, which TCP users do not
// need. The targets msgtrans and quic both provide: native, and the JVM (desktop and Android apps; quic's TLS through
// openssl-kotlin's JNI library, its UDP through neton-io's NIO reactor), bytecode 1.8 like msgtrans.
kotlin {
    // Keep JVM 8 bytecode. Common and Native APIs use the Kotlin 2.5 standard library.
    jvm {
        compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_1_8)
    }

    macosArm64(); linuxX64(); linuxArm64()
    iosArm64(); iosSimulatorArm64(); iosX64()

    sourceSets {
        commonMain.dependencies {
            api(project(":msgtrans"))
            api("com.netonstream:quic:0.3.1")
            // lookupHost, used directly (quic 0.3.1 brings the same io).
            api("com.netonstream:io:0.4.1")
        }
        commonTest.dependencies { implementation(kotlin("test")) }
        nativeTest.dependencies {
            // Test certificates (a CA and leaves) generated with OpenSSL at test time.
            implementation("com.netonstream:quic-testkit:0.3.1")
        }
    }
}

// interop/android-smoke.sh: the JVM test classes with their runtime classpath, to dex for an Android device.
tasks.register("androidSmokeClasspath") {
    val test = kotlin.jvm().compilations.getByName("test")
    dependsOn(test.compileTaskProvider)
    val files = test.output.allOutputs + test.runtimeDependencyFiles!!
    val out = layout.buildDirectory.file("android-smoke/classpath.txt")
    outputs.file(out)
    doLast {
        out.get().asFile.apply { parentFile.mkdirs(); writeText(files.joinToString("\n") { it.absolutePath }) }
    }
}

