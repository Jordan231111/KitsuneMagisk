plugins {
    alias(libs.plugins.android.library)
    kotlin("plugin.parcelize")
    alias(libs.plugins.moshix)
    alias(libs.plugins.ksp)
    alias(libs.plugins.wire)
}

setupCoreLib()

ksp {
    arg("room.generateKotlin", "true")
}

wire {
    kotlin {}
}

android {
    namespace = "com.topjohnwu.magisk.core"

    defaultConfig {
        val updateTrust = groovy.json.JsonSlurper().parse(rootFile("updates/trust.json")) as Map<*, *>
        val defaultChannel = updateTrust["default_channel"]
        require(defaultChannel == "stable" || defaultChannel == "beta") { "Unsupported default update channel" }
        buildConfigField("String", "DEFAULT_UPDATE_CHANNEL", groovy.json.JsonOutput.toJson(defaultChannel))
        buildConfigField("String", "APP_PACKAGE_NAME", "\"$APP_ID\"")
        buildConfigField("int", "APP_VERSION_CODE", "${Config.versionCode}")
        buildConfigField("String", "APP_VERSION_NAME", "\"${Config.version}\"")
        buildConfigField("String", "PRODUCT_CHANNEL", "\"$PRODUCT_CHANNEL\"")
        buildConfigField("String", "PRODUCT_NAME", "\"$PRODUCT_NAME\"")
        buildConfigField("String", "UPSTREAM_BASE", "\"$UPSTREAM_BASE\"")
        buildConfigField("int", "MAGISK_COMPAT_VERSION_CODE", "${Config.compatVersionCode}")
        buildConfigField("int", "PROTOCOL_VERSION", "${Config.protocolVersion}")
        buildConfigField("int", "STUB_VERSION", Config.stubVersion)
        consumerProguardFile("proguard-rules.pro")
    }

    buildFeatures {
        aidl = true
        buildConfig = true
    }

    buildTypes {
        all {
            buildConfigField("String", "BUILD_ID", "\"${Config.buildId(name)}\"")
            buildConfigField("String", "BUILD_INFO_JSON", groovy.json.JsonOutput.toJson(Config.buildInfo(name)))
        }
    }

    compileOptions {
        isCoreLibraryDesugaringEnabled = true
    }
}

dependencies {
    api(project(":shared"))
    coreLibraryDesugaring(libs.jdk.libs)

    api(libs.timber)
    api(libs.markwon.core)
    implementation(libs.bcpkix)
    implementation(libs.commons.compress)
    implementation(libs.xz)
    implementation(libs.wire.runtime)

    api(libs.libsu.core)
    api(libs.libsu.service)
    api(libs.libsu.nio)

    implementation(libs.retrofit)
    implementation(libs.retrofit.moshi)
    implementation(libs.retrofit.scalars)

    implementation(libs.okhttp)
    implementation(libs.okhttp.logging)
    implementation(libs.okhttp.dnsoverhttps)

    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)

    implementation(libs.core.splashscreen)
    implementation(libs.core.ktx)
    implementation(libs.activity)
    implementation(libs.collection.ktx)
    implementation(libs.profileinstaller)

    // Most instrumentation tests live in this module.
    // However, we don't want to bundle test dependencies.
    // That's why we make it compileOnly.
    testImplementation(libs.junit4)
    compileOnly(libs.test.junit)
    compileOnly(libs.test.uiautomator)
}
