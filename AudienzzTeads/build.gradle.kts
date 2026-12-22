import com.vanniktech.maven.publish.AndroidSingleVariantLibrary
import com.vanniktech.maven.publish.SonatypeHost

/*
 * Optional Teads mediation for the Audienzz SDK, published as `com.audienzz:sdk-teads`. Only
 * publishers that sell to Teads add it; everyone else keeps the Teads SDK out of their app.
 *
 * Teads serves through Ad Manager as a custom event (Teads' GMA adapter). This module brings the
 * adapter and does the per-slot work the core SDK cannot do without the Teads SDK: Teads settings on
 * every request and a slot that follows the creative's aspect ratio. The core SDK finds it at
 * runtime (TeadsMediationPartner) — see the README.
 */
plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.maven.publish)
    `maven-publish`
    `signing`
}

// Released together with the core SDK, under the same version.
evaluationDependsOn(":Audienzz")
version = project(":Audienzz").version

android {
    namespace = "org.audienzz.mobile.teads"
    compileSdk = libs.versions.sdk.compile.get().toInt()
    buildToolsVersion = libs.versions.build.tools.version.get()

    defaultConfig {
        minSdk = libs.versions.sdk.min.get().toInt()
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        targetCompatibility(libs.versions.jvm.target.asProvider().get().toInt())
        sourceCompatibility(libs.versions.jvm.target.asProvider().get().toInt())
    }

    kotlinOptions {
        jvmTarget = libs.versions.jvm.target.kotlin.get()
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    implementation(platform(libs.kotlin.bom))
    implementation(libs.bundles.kotlin.bom)

    implementation(project(":Audienzz"))
    implementation(libs.gms.ads)
    // `api` so the app can use Teads' own settings classes directly for anything not wrapped here.
    api(libs.teads.sdk)
    api(libs.teads.admob.adapter)

    testImplementation(libs.test.junit)

    detektPlugins(libs.detekt.formatting)
}

signing {
    useGpgCmd()
}

mavenPublishing {
    configure(AndroidSingleVariantLibrary())
    publishToMavenCentral(SonatypeHost.CENTRAL_PORTAL, automaticRelease = true)
    signAllPublications()
    coordinates("com.audienzz", "sdk-teads", version.toString())
    pom {
        name.set("Audienzz Teads mediation")
        description.set("Optional Teads mediation for the Audienzz Android SDK")
        inceptionYear.set("2026")
        url.set("https://github.com/audienzz/audienzz-android-sdk/blob/main/README.md")
        licenses {
            license {
                name.set("The Apache License, Version 2.0")
                url.set("http://www.apache.org/licenses/LICENSE-2.0.txt")
            }
        }
        developers {
            developer {
                id.set("mirko.mikulic@audienzz.ch")
                name.set("Mirko Mikulic")
                url.set("https://github.com/audienzz")
            }
        }
        scm {
            connection.set("scm:git:git://github.com/audienzz/audienzz-android-sdk.git")
            developerConnection.set("scm:git:ssh://github.com/audienzz/audienzz-android-sdk.git")
            url.set("https://github.com/audienzz/audienzz-android-sdk")
        }
    }
}
