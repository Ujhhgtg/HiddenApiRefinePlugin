plugins {
    java
    `java-gradle-plugin`
    `maven-publish`
    signing
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

dependencies {
    compileOnly(gradleApi())

    implementation(project(":annotation"))
    implementation(project(":annotation-processor"))

    compileOnly(libs.android.gradle)
    implementation(libs.asm.all)

    testImplementation(libs.android.gradle)
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<Test> {
    useJUnitPlatform()
}

gradlePlugin {
    plugins {
        create("HiddenApiRefine") {
            id = project.group.toString()
            displayName = "HiddenApiRefine"
            description = "A Gradle plugin that improves the experience when developing Android apps, especially system tools, that use hidden APIs."
            implementationClass = "dev.rikka.tools.refine.RefinePlugin"
        }
    }
}

afterEvaluate {
    publishing {
        publications {
            named("pluginMaven", MavenPublication::class) {
                artifactId = project.name
            }
        }
    }
}
