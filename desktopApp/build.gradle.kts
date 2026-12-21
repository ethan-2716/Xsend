plugins {
    kotlin("jvm")
    id("org.jetbrains.compose")
    id("org.jetbrains.kotlin.plugin.compose")
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(project(":core"))
    implementation(compose.desktop.currentOs)
    implementation(compose.material3)
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.9.0")
}

compose.desktop {
    application {
        mainClass = "io.github.xsend.desktop.MainKt"
        nativeDistributions {
            packageName = "Xsend"
            packageVersion = "0.2.0"
            description = "Simple LAN file transfer with local web entry"
            vendor = "Xsend"
        }
    }
}
