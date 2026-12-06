#!/usr/bin/env -S kotlinr -Xplugin=/Users/sgopal1/.sdkman/candidates/kotlin/current/lib/kotlinx-serialization-compiler-plugin.jar
// @file:Repository("https://maven.google.com")
@file:DependsOn("io.ktor:ktor-client-core:3.6.2")
@file:DependsOn("io.ktor:ktor-client-cio:3.6.2")
@file:DependsOn("io.ktor:ktor-client-java:3.6.2")
@file:DependsOn("io.ktor:ktor-client-auth:3.6.2")
@file:DependsOn("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
@file:DependsOn("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
@file:DependsOn("org.jetbrains.kotlinx:kotlinx-datetime:0.8.0")
@file:DependsOn("org.slf4j:slf4j-simple:2.1.0-alpha1")
@file:DependsOn("com.microsoft.playwright:playwright:1.62.0")
// @file:Import("common.main.kts")

@file:CompilerOptions("-jvm-target", "21")

import com.microsoft.playwright.*
import kotlinx.coroutines.*
import kotlinx.serialization.*
import kotlinx.serialization.json.*
import kotlin.time.Duration.Companion.seconds

// val pluginJar = Unit::class.java.protectionDomain.codeSource.location.toURI().toPath().parent /
// "kotlinx-serialization-compiler-plugin.jar"

@Serializable data class Lang(val name: String, val version: String)

val arg = args.firstOrNull() ?: "Kotlin"

println("Hello $arg!")

val serialized = Json.encodeToString(Lang("Kotlin", KotlinVersion.CURRENT.toString()))

println(serialized)

val javaVer = System.getProperty("java.version")
val deserialized = Json.decodeFromString<Lang>("""{"name" : "Java", "version": "$javaVer"}""")

println(deserialized)

runBlocking {
  delay(1.seconds)
  println("Done!")
}

fun recordBrowser() {
  CLI.main(arrayOf("codegen", "-o", "record.java"))
}

fun playbackBrowser() {
  Playwright.create().use { playwright ->
    val browser = playwright.chromium().launch(BrowserType.LaunchOptions().setHeadless(true))

    browser.newContext().newPage().apply {
      navigate("https://www.google.com/search?q=kotlinlang&oq=kotlinlang")
      click("text=Kotlin Programming Language")
      assert(url() == "https://kotlinlang.org/")
      click("#kotlin-code-example-simplest div div div div")
      click("text=[X]")
      close()
    }
  }
}
