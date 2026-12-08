plugins { id("com.android.library"); id("org.jetbrains.kotlin.android") }
android { namespace = "com.ringfitness.capture"; compileSdk = 36
 defaultConfig { minSdk = 30 }
 compileOptions { sourceCompatibility = JavaVersion.VERSION_11; targetCompatibility = JavaVersion.VERSION_11 }
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11) } }
dependencies { testImplementation("junit:junit:4.13.2") }
