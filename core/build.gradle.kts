plugins {
    `java-library`
    id("org.jetbrains.kotlin.jvm")
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

dependencies {
    api("com.hierynomus:smbj:0.15.0")
    // 0.40.0 drops net.i2p.crypto:eddsa (CVE-2020-36843) and uses BouncyCastle for Ed25519 (ADR-59).
    api("com.hierynomus:sshj:0.40.0")
    // One BouncyCastle version for smbj and sshj (sshj asks for an older bcpkix).
    api("org.bouncycastle:bcprov-jdk18on:1.85.2")
    implementation("org.bouncycastle:bcpkix-jdk18on:1.85")
    api("commons-net:commons-net:3.11.1")
    api("com.squareup.okhttp3:okhttp:4.12.1")
    api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.1")
    testImplementation("junit:junit:4.13.2")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("org.jetbrains.kotlin:kotlin-test-junit:2.1.21")
    testRuntimeOnly("org.slf4j:slf4j-nop:2.0.17")
}

tasks.test {
    testLogging {
        events("passed", "failed", "skipped")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        showStandardStreams = true
    }
    systemProperty("smb.test.enabled", System.getProperty("smb.test.enabled", "true"))
}

tasks.register("printRuntimeClasspath") {
    val cp = configurations.named("runtimeClasspath")
    val jar = tasks.named<Jar>("jar")
    dependsOn(jar)
    doLast { println("CP=" + (listOf(jar.get().archiveFile.get().asFile) + cp.get().files).joinToString(":")) }
}
