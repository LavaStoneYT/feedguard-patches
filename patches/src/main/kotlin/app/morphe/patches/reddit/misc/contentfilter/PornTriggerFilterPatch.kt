/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.patches.reddit.misc.contentfilter

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstruction
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.getInstruction
import app.morphe.patcher.extensions.InstructionExtensions.removeInstruction
import app.morphe.patcher.patch.ApkFileType
import app.morphe.patcher.patch.AppTarget
import app.morphe.patcher.patch.Compatibility
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.patch
import app.morphe.patches.reddit.misc.collapsedcomments.commentCollapsedSetterPatch
import app.morphe.patches.reddit.misc.settings.settingsPatch
import app.morphe.util.setExtensionIsPatchIncluded
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.reference.MethodReference

private const val EXTENSION_CLASS =
    "Lapp/morphe/extension/reddit/patches/PornTriggerFilterPatch;"
private const val FEED_ELEMENT_INTERFACE =
    $$"Lapp/morphe/extension/reddit/patches/PornTriggerFilterPatch$FeedElement;"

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
val pornTriggerFilterPatch = patch(
    name = "Porn trigger filter",
    description = "Adds an option to hide posts and comments that an AI safety model detects as porn triggers, using your own API keys."
) {
    compatibleWith(COMPATIBILITY_REDDIT_2026_37_0)

    dependsOn(
        settingsPatch,
        commentCollapsedSetterPatch,
    )

    execute {
        // The base class of all feed elements has a public link id method.
        FeedElementGetLinkIdFingerprint.classDef.interfaces.add(FEED_ELEMENT_INTERFACE)

        // Register every post when its model is created, and scan it.
        LinkConstructorFingerprint.method.apply {
            findReturnVoidIndices().forEach { returnIndex ->
                addInstruction(
                    returnIndex,
                    "invoke-static/range { p0 .. p0 }, $EXTENSION_CLASS->setLink(Lcom/reddit/domain/model/Link;)V"
                )
            }
        }

        // Replace the body of the NSFW getter. A post the filter hides is reported as
        // NSFW, so the app blurs the media and offers its native tap to view.
        LinkGetOver18Fingerprint.method.apply {
            val implementation = implementation
                ?: throw PatchException("No implementation of getOver18")

            while (implementation.instructions.size > 0) {
                removeInstruction(0)
            }

            addInstructions(
                0,
                """
                    invoke-static { p0 }, $EXTENSION_CLASS->getOver18(Lcom/reddit/domain/model/Link;)Z
                    move-result v0
                    return v0
                """
            )
        }

        // Modern feed pages. The hook runs after the hooks of the other feed filter
        // patches, and removes the hidden comment elements, such as the comment
        // results of a search.
        FeedElementProcessorFingerprint.method.addInstructions(
            insertionIndexAfterExtensionFilterHooks(FeedElementProcessorFingerprint.method),
            """
                invoke-static/range { p2 .. p2 }, $EXTENSION_CLASS->filterFeedElements(Ljava/util/List;)Ljava/util/List;
                move-result-object p2
            """
        )

        // The comments loaded for a post. Hidden comments are collapsed, so the user
        // can expand them to view anyway.
        CommentsResultConstructorFingerprint.let {
            val commentsMatch = it.instructionMatches.first()
            val register = commentsMatch.getInstruction<TwoRegisterInstruction>().registerA

            it.method.addInstructions(
                commentsMatch.index,
                """
                    invoke-static { v$register }, $EXTENSION_CLASS->filterComments(Ljava/util/List;)Ljava/util/List;
                    move-result-object v$register
                """
            )
        }

        // The texts of feed elements that have no post model, such as the comment
        // results of a search, are passed to the extension by link id.
        PostTitleElementConstructorFingerprint.passTextFields(4, 5)
        PreviewTextElementConstructorFingerprint.passTextFields(4, 7)
        RichTextElementConstructorFingerprint.passTextFields(4)

        setExtensionIsPatchIncluded(EXTENSION_CLASS)
    }
}

/**
 * Passes the text fields of a feed element constructor to the extension, after each
 * field is set. The fields are inserted from the last one, so the instruction indexes
 * of the earlier fields are unchanged.
 *
 * @param fieldIndexes Instruction match indexes of the text fields.
 */
private fun Fingerprint.passTextFields(vararg fieldIndexes: Int) {
    fieldIndexes.sortedDescending().forEach { matchIndex ->
        val match = instructionMatches[matchIndex]
        val fieldInstruction = match.getInstruction<TwoRegisterInstruction>()
        val elementRegister = fieldInstruction.registerB
        val valueRegister = fieldInstruction.registerA

        method.addInstruction(
            match.index + 1,
            "invoke-static { v$elementRegister, v$valueRegister }, $EXTENSION_CLASS->" +
                    "setElementText(${FEED_ELEMENT_INTERFACE}Ljava/lang/String;)V"
        )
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
