/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.patches.reddit.misc.quota

import app.morphe.patcher.extensions.InstructionExtensions.addInstruction
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.extensions.InstructionExtensions.getInstruction
import app.morphe.patcher.patch.ApkFileType
import app.morphe.patcher.patch.AppTarget
import app.morphe.patcher.patch.Compatibility
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.patch
import app.morphe.patcher.util.smali.ExternalLabel
import app.morphe.patches.reddit.misc.settings.settingsPatch
import app.morphe.util.setExtensionIsPatchIncluded
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.MethodReference

private const val EXTENSION_CLASS =
    "Lapp/morphe/extension/reddit/patches/DailyQuotaPatch;"
private const val FEED_ELEMENT_INTERFACE =
    $$"Lapp/morphe/extension/reddit/patches/DailyQuotaPatch$FeedElement;"

/**
 * Reddit 2026.37.0, the only version this patch was tested with.
 */
private val COMPATIBILITY_REDDIT_2026_37_0 = Compatibility(
    name = "Reddit",
    packageName = "com.reddit.frontpage",
    apkFileType = ApkFileType.APKM,
    appIconColor = 0xFF4500,
    signatures = setOf(
        "970b91143813b4c9d5f3634f672c9fcaa5621b4efaaedafd6c235cbbb869736f"
    ),
    targets = listOf(
        AppTarget(
            version = "2026.37.0",
            minSdk = 29
        )
    )
)

@Suppress("unused")
val dailyPostQuotaPatch = patch(
    name = "Daily post quota",
    description = "Adds an option to limit how many posts are shown per day in the home and search feeds."
) {
    compatibleWith(COMPATIBILITY_REDDIT_2026_37_0)

    dependsOn(settingsPatch)

    execute {
        // The base class of all feed elements has a public link id method.
        FeedElementGetLinkIdFingerprint.classDef.interfaces.add(FEED_ELEMENT_INTERFACE)

        // Modern feed pages. The hook is inserted after the hooks that other patches
        // added at the start of the method, so only posts that survive the other feed
        // filters are counted.
        FeedElementProcessorFingerprint.method.addInstructions(
            insertionIndexAfterExtensionFilterHooks(FeedElementProcessorFingerprint.method),
            """
                invoke-static/range { p1 .. p2 }, $EXTENSION_CLASS->filterFeedElements(Ljava/lang/Enum;Ljava/util/List;)Ljava/util/List;
                move-result-object p2
            """
        )

        // Register the posts of the feed, so promoted posts and blank ads are not counted,
        // and capture the suggested communities of the end card.
        LinkConstructorFingerprint.method.apply {
            findReturnVoidIndices().forEach { returnIndex ->
                addInstruction(
                    returnIndex,
                    "invoke-static/range { p0 .. p0 }, $EXTENSION_CLASS->setLink(Lcom/reddit/domain/model/Link;)V"
                )
            }
        }

        // The main activity shows the end card.
        MainActivityOnCreateFingerprint.method.addInstruction(
            0,
            "invoke-static/range { p0 .. p0 }, $EXTENSION_CLASS->onMainActivityCreate(Landroid/app/Activity;)V"
        )

        // Auto refresh reloads the feed and scrolls it to the top, which cannot show
        // new posts at the quota, so it is skipped.
        AutoRefreshFeedFingerprint.let {
            it.method.apply {
                val newEvent = it.instructionMatches.first()
                val sendEvent = it.instructionMatches.last()
                // The new-instance overwrites its register, so it is free before it.
                val freeRegister = newEvent.getInstruction<OneRegisterInstruction>().registerA

                addInstructionsWithLabels(
                    newEvent.index,
                    """
                        invoke-static { }, $EXTENSION_CLASS->skipAutoRefresh()Z
                        move-result v$freeRegister
                        if-nez v$freeRegister, :morphe_quota_skip_refresh
                    """,
                    ExternalLabel("morphe_quota_skip_refresh", getInstruction(sendEvent.index + 1))
                )
            }
        }

        setExtensionIsPatchIncluded(EXTENSION_CLASS)
    }
}

/**
 * @return The indices of every return-void of the method.
 */
private fun Method.findReturnVoidIndices(): List<Int> {
    val indices = mutableListOf<Int>()
    val instructions = implementation?.instructions ?: return indices
    for ((index, instruction) in instructions.withIndex()) {
        if (instruction.opcode == Opcode.RETURN_VOID) {
            indices.add(index)
        }
    }
    if (indices.isEmpty()) {
        throw PatchException("No return-void in $this")
    }
    return indices
}

/**
 * @return The index after the filter hooks that patches of the extension added at the
 *         start of the method. The hook of this patch runs last in the chain of hooks,
 *         so it sees the elements that the other filters kept.
 */
private fun insertionIndexAfterExtensionFilterHooks(method: Method): Int {
    val instructions = method.implementation?.instructions
        ?: throw PatchException("No implementation of $method")

    var index = 0
    val instructionCount = instructions.count()
    while (index + 1 < instructionCount) {
        val instruction = instructions.elementAt(index)
        val next = instructions.elementAt(index + 1)

        if (instruction !is ReferenceInstruction || next.opcode != Opcode.MOVE_RESULT_OBJECT) {
            break
        }

        val reference = instruction.reference as? MethodReference ?: break
        if (instruction.opcode != Opcode.INVOKE_STATIC
            && instruction.opcode != Opcode.INVOKE_STATIC_RANGE
        ) {
            break
        }
        if (!reference.definingClass.startsWith("Lapp/morphe/extension/")
            || reference.returnType != "Ljava/util/List;"
        ) {
            break
        }

        index += 2
    }

    return index
}
