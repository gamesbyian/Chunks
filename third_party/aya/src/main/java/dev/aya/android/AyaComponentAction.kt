package dev.aya.android

import android.app.Activity

/**
 * A stable, typed action surface for Android UI builders, workflow graphs and
 * future platform adapters. It delegates to the same exact-version-guarded SDK
 * paths as host-written Kotlin. It NEVER starts a receiver automatically,
 * monitors assistant responses or receives generated files.
 *
 * The result only reports opening local AYA UI or local rejection. It does not
 * report that Android sharing was completed or a recipient accepted anything.
 *
 * This is intentionally independent of Compose/Flutter/React Native/Godot.
 * Their optional bridges should call these actions rather than fork transport.
 */
sealed class AyaComponentAction {
    abstract fun launch(activity: Activity, text: String? = null): AyaBundledLaunchResult

    /** Help action for existing buttons, menus, nodes and visual workflows. */
    data class Help @JvmOverloads constructor(
        val guideAsset: String = "aya-guide.md",
        val screenName: String? = null,
        val askQuestion: Boolean = true,
        val questionOrigin: AyaInputOrigin = AyaInputOrigin.HOST_SUPPLIED
    ) : AyaComponentAction() {
        override fun launch(activity: Activity, text: String?): AyaBundledLaunchResult =
            Aya.launchBundled(
                activity = activity,
                guideAsset = guideAsset,
                screenName = screenName,
                question = text,
                askQuestion = askQuestion,
                questionOrigin = questionOrigin
            )
    }

    /** Image generation; host supplies verified constraints and manual import steps. */
    data class GenerateImage @JvmOverloads constructor(
        val task: AyaCreativeTask,
        val guideAsset: String = "aya-guide.md",
        val screenName: String? = null,
        val askDirection: Boolean = true,
        val questionOrigin: AyaInputOrigin = AyaInputOrigin.HOST_SUPPLIED
    ) : AyaComponentAction() {
        override fun launch(activity: Activity, text: String?): AyaBundledLaunchResult =
            Aya.launchCreativeBundled(
                activity = activity,
                task = task,
                guideAsset = guideAsset,
                screenName = screenName,
                direction = text,
                askDirection = askDirection,
                questionOrigin = questionOrigin
            )
    }

    /** Language/personality pack handoff; the host alone validates imported packs. */
    data class Translation @JvmOverloads constructor(
        val task: AyaTranslationTask,
        val kitAsset: String = "aya-translation-kit.md",
        val guideAsset: String = "aya-guide.md",
        val screenName: String? = "Language",
        val askDirection: Boolean = false,
        val questionOrigin: AyaInputOrigin = AyaInputOrigin.HOST_SUPPLIED
    ) : AyaComponentAction() {
        override fun launch(activity: Activity, text: String?): AyaBundledLaunchResult =
            Aya.launchTranslationBundled(
                activity = activity,
                task = task,
                kitAsset = kitAsset,
                guideAsset = guideAsset,
                screenName = screenName,
                direction = text,
                askDirection = askDirection,
                questionOrigin = questionOrigin
            )
    }
    /** Structured output request; only the host can recognize or import the result. */
    data class Structured @JvmOverloads constructor(
        val task: AyaStructuredTask,
        val kitAsset: String = "aya-structured-kit.md",
        val guideAsset: String = "aya-guide.md",
        val screenName: String? = "Importable artifact",
        val askDirection: Boolean = true,
        val questionOrigin: AyaInputOrigin = AyaInputOrigin.HOST_SUPPLIED
    ) : AyaComponentAction() {
        override fun launch(activity: Activity, text: String?): AyaBundledLaunchResult =
            Aya.launchStructuredBundled(
                activity = activity,
                task = task,
                kitAsset = kitAsset,
                guideAsset = guideAsset,
                screenName = screenName,
                direction = text,
                askDirection = askDirection,
                questionOrigin = questionOrigin
            )
    }

    /**
     * Filesystem recipe-authoring handoff for hosts with a REAL importer.
     * The optional snapshot is host-scanned, explicitly approved by the user,
     * identity-checked, and never interpreted or executed by AYA.
     */
    data class Filesystem @JvmOverloads constructor(
        val task: AyaFilesystemTask,
        val kitAsset: String = "aya-filesystem-kit.md",
        val guideAsset: String = "aya-guide.md",
        val screenName: String? = "Automation",
        val askDirection: Boolean = true,
        val approvedSnapshotJson: String? = null,
        val questionOrigin: AyaInputOrigin = AyaInputOrigin.HOST_SUPPLIED
    ) : AyaComponentAction() {
        override fun launch(activity: Activity, text: String?): AyaBundledLaunchResult =
            Aya.launchFilesystemBundled(
                activity = activity,
                task = task,
                kitAsset = kitAsset,
                guideAsset = guideAsset,
                screenName = screenName,
                direction = text,
                askDirection = askDirection,
                snapshotJson = approvedSnapshotJson,
                questionOrigin = questionOrigin
            )
    }

}
