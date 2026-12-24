plugins {
    id("org.jetbrains.kotlin.jvm")
    application
}

kotlin { jvmToolchain(17) }

dependencies {
    // Android's own TLS does not take Ed25519 certificates, which are what
    // a Wild OS device proves itself with.
    api("org.bouncycastle:bctls-jdk18on:1.87")
    api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.10.0")
    testImplementation("junit:junit:4.13.2")
}

// A phone on the command line, for tests/daemon.sh.
application { mainClass.set("io.wildos.link.proto.PeerKt") }
