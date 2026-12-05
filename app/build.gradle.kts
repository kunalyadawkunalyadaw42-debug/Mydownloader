import com.android.build.api.instrumentation.AsmClassVisitorFactory
import com.android.build.api.instrumentation.ClassContext
import com.android.build.api.instrumentation.ClassData
import com.android.build.api.instrumentation.FramesComputationMode
import com.android.build.api.instrumentation.InstrumentationParameters
import com.android.build.api.instrumentation.InstrumentationScope
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes

plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.example.mydownloader"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.mydownloader.browser"
        minSdk = 26
        targetSdk = 37
        versionCode = 3
        versionName = "1.2"
        multiDexEnabled = true

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    val releaseKeystoreFile = rootProject.file("keystore/my_downloader_release.jks")
    if (releaseKeystoreFile.exists()) {
        signingConfigs {
            create("release") {
                storeFile = releaseKeystoreFile
                storePassword = "MyDownloader#2026"
                keyAlias = "my_downloader_key"
                keyPassword = "MyDownloader#2026"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = false
            if (releaseKeystoreFile.exists()) {
                signingConfig = signingConfigs.getByName("release")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    buildFeatures {
        viewBinding = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
        isCoreLibraryDesugaringEnabled = true
    }
}

dependencies {
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs_nio:2.1.4")
    implementation("com.github.TeamNewPipe:NewPipeExtractor:v0.27.1")
    implementation("com.github.naman14:TAndroidLame:1.1") {
        exclude(group = "com.android.support")
    }
    implementation("androidx.multidex:multidex:2.0.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.google.code.gson:gson:2.10.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation("androidx.fragment:fragment-ktx:1.8.5")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.core.ktx)
    implementation(libs.material)
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
}

abstract class UrlCodecAsmFactory : AsmClassVisitorFactory<InstrumentationParameters.None> {
    override fun createClassVisitor(
        classContext: ClassContext,
        nextClassVisitor: ClassVisitor
    ): ClassVisitor {
        val api = instrumentationContext.apiVersion.get()
        return object : ClassVisitor(api, nextClassVisitor) {
            override fun visitMethod(
                access: Int,
                name: String?,
                descriptor: String?,
                signature: String?,
                exceptions: Array<out String>?
            ): MethodVisitor? {
                val mv = super.visitMethod(access, name, descriptor, signature, exceptions)
                    ?: return null
                return object : MethodVisitor(api, mv) {
                    override fun visitMethodInsn(
                        opcode: Int,
                        owner: String?,
                        name: String?,
                        descriptor: String?,
                        isInterface: Boolean
                    ) {
                        if (opcode == Opcodes.INVOKESTATIC &&
                            owner == "java/net/URLDecoder" &&
                            name == "decode" &&
                            descriptor == "(Ljava/lang/String;Ljava/nio/charset/Charset;)Ljava/lang/String;"
                        ) {
                            super.visitMethodInsn(
                                Opcodes.INVOKESTATIC,
                                "com/example/mydownloader/UrlCodecCompat",
                                "decode",
                                descriptor,
                                false
                            )
                        } else if (opcode == Opcodes.INVOKESTATIC &&
                            owner == "java/net/URLEncoder" &&
                            name == "encode" &&
                            descriptor == "(Ljava/lang/String;Ljava/nio/charset/Charset;)Ljava/lang/String;"
                        ) {
                            super.visitMethodInsn(
                                Opcodes.INVOKESTATIC,
                                "com/example/mydownloader/UrlCodecCompat",
                                "encode",
                                descriptor,
                                false
                            )
                        } else {
                            super.visitMethodInsn(opcode, owner, name, descriptor, isInterface)
                        }
                    }
                }
            }
        }
    }

    override fun isInstrumentable(classData: ClassData): Boolean {
        val cls = classData.className
        if (cls.startsWith("org.schabi.newpipe.")) return true
        return !cls.startsWith("com.example.mydownloader.") &&
            !cls.startsWith("androidx.") &&
            !cls.startsWith("android.") &&
            !cls.startsWith("kotlin.") &&
            !cls.startsWith("kotlinx.") &&
            !cls.startsWith("java.")
    }
}

androidComponents {
    onVariants { variant ->
        variant.instrumentation.transformClassesWith(
            UrlCodecAsmFactory::class.java,
            InstrumentationScope.ALL
        ) {}
        variant.instrumentation.setAsmFramesComputationMode(
            FramesComputationMode.COPY_FRAMES
        )
    }
}
