plugins {
    id("java")
    application
}

group = "jetbrains.filedownloader"
version = "1.0-SNAPSHOT"

repositories {
    mavenCentral()
}

dependencies {
    testImplementation(platform("org.junit:junit-bom:6.0.0"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
}

application {
    mainClass.set("jetbrains.filedownloader.Main")
}

tasks.named<JavaExec>("run") {
    if (project.hasProperty("args")) {
        args = (project.property("args") as String).split(" ").toList()
    }
}