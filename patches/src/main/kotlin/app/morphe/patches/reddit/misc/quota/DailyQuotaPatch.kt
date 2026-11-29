/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.patches.reddit.misc.quota

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstruction
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.extensions.InstructionExtensions.getInstruction
import app.morphe.patcher.fieldAccess
import app.morphe.patcher.methodCall
import app.morphe.patcher.patch.ApkFileType
import app.morphe.patcher.patch.AppTarget
import app.morphe.patcher.patch.Compatibility
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.patch.patch
import app.morphe.patcher.string
import app.morphe.patcher.util.smali.ExternalLabel
import app.morphe.patcher.util.addPatchInterface
import app.morphe.patcher.util.getFreeRegisterProvider
import app.morphe.patches.reddit.layout.tabletgrid.FEED_TYPE_CLASS
import app.morphe.patches.reddit.layout.tabletgrid.LatestFeedScreenFingerprint
import app.morphe.patches.reddit.misc.feed.feedHookPatch
import app.morphe.patches.reddit.misc.feed.listFeedStateType
import app.morphe.patches.reddit.misc.settings.settingsPatch
import app.morphe.util.setExtensionIsPatchIncluded
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.formats.Instruction3rc
import com.android.tools.smali.dexlib2.iface.reference.MethodReference

private const val EXTENSION_CLASS =
    "Lapp/morphe/extension/reddit/patches/DailyQuotaPatch;"
private const val FEED_ELEMENT_INTERFACE =
    $$"Lapp/morphe/extension/reddit/patches/DailyQuotaPatch$FeedElement;"
private const val LIST_ITEM_INTERFACE =
    $$"Lapp/morphe/extension/reddit/patches/DailyQuotaPatch$ListItem;"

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

    dependsOn(settingsPatch, feedHookPatch)

    execute {
        // The base class of all feed elements has a public link id method.
        FeedElementGetLinkIdFingerprint.classDef.interfaces.add(FEED_ELEMENT_INTERFACE)

        // Modern feed pages. The hook is inserted after the hooks that other patches
        // added at the start of the method, so only posts that survive the other feed
        // filters are counted. The extension admits no more posts than the quota
        // allows, truncates the page at the post beyond it and records the order of
        // the admitted elements.
        FeedElementProcessorFingerprint.method.addInstructions(
            insertionIndexAfterExtensionFilterHooks(FeedElementProcessorFingerprint.method),
            """
                invoke-static/range { p1 .. p2 }, $EXTENSION_CLASS->filterFeedElements(Ljava/lang/Enum;Ljava/util/List;)Ljava/util/List;
                move-result-object p2
            """
        )

        // Register the posts of the feed, so promoted posts and blank ads are not counted.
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

        // region Visibility counting.

        // The list feed state class of this app version, resolved by the feed hook
        // patch from the feed screen composable.
        val stateType = listFeedStateType

        // The layout info getter of the state: the only parameterless method of the
        // state class that returns an object, which is the layout info of the list.
        val layoutInfoGetter = Fingerprint(
            definingClass = { stateType },
            custom = { method, _ ->
                method.parameterTypes.isEmpty() && method.returnType.startsWith("L")
            }
        ).method
        val layoutInfoType = layoutInfoGetter.returnType

        // The update of the scroll position, which runs on every layout pass of the
        // list with the freshly constructed layout info.
        Fingerprint(
            definingClass = { stateType },
            parameters = listOf(layoutInfoType, "Z", "Z"),
            returnType = "V"
        ).method.addInstructions(
            0,
            """
                invoke-static/range { p0 .. p1 }, $EXTENSION_CLASS->onLayoutPass(Ljava/lang/Object;Ljava/lang/Object;)V
            """
        )

        // The constructor of the layout info: the visible items, the viewport start
        // and the viewport end are its parameters, passed to the extension with the
        // constructed instance.
        Fingerprint(
            definingClass = { layoutInfoType },
            name = "<init>",
            filters = listOf(
                fieldAccess(
                    opcode = Opcode.IPUT_OBJECT,
                    type = "Ljava/util/List;"
                )
            )
        ).let { layoutInfoConstructor ->
            layoutInfoConstructor.method.apply {
                val listParameter = parameterTypes.indexOfFirst { it == "Ljava/util/List;" }
                if (listParameter < 0) {
                    throw PatchException("No visible items parameter in $this")
                }

                // The register of the list parameter, with the wide parameters before
                // it counted, and the two viewport offsets right behind it.
                val listRegister = registerOf(listParameter)

                addInstructions(
                    implementation!!.instructions.count() - 1,
                    """
                        invoke-static/range { p0 .. p0 }, $EXTENSION_CLASS->onLayoutInfoOwner(Ljava/lang/Object;)V
                        invoke-static/range { p$listRegister .. p${listRegister + 2} }, $EXTENSION_CLASS->onLayoutInfo(Ljava/util/List;II)V
                    """
                )
            }

            // The item type of the visible items is the first parameter of the layout
            // info constructor.
            val itemType = layoutInfoConstructor.method.parameterTypes[0].toString()

            // The offset and the size of an item are the placement fields of the item
            // class of this app version: the offset field is written by the placement
            // call of the item, and the size field is the field the average item size
            // of the layout info is computed from. Both were verified against the
            // smali of exactly 2026.37.0.
            val offsetField = itemPlacementFields(itemType).first()
            val sizeField = itemPlacementFields(itemType).last()

            // The per item bridges: the key and the index of the item are public
            // methods of the item class, and its offset and size are fields.
            mutableClassDefBy(itemType).apply {
                addPatchInterface(
                    LIST_ITEM_INTERFACE,
                    "patch_getKey",
                    """
                        invoke-virtual { p0 }, $itemType->getKey()Ljava/lang/Object;
                        move-result-object v0
                        return-object v0
                    """
                )
                addPatchInterface(
                    LIST_ITEM_INTERFACE,
                    "patch_getIndex",
                    """
                        invoke-virtual { p0 }, $itemType->getIndex()I
                        move-result v0
                        return v0
                    """
                )
                addPatchInterface(
                    LIST_ITEM_INTERFACE,
                    "patch_getOffset",
                    """
                        iget v0, p0, $itemType->$offsetField:I
                        return v0
                    """
                )
                addPatchInterface(
                    LIST_ITEM_INTERFACE,
                    "patch_getSize",
                    """
                        iget v0, p0, $itemType->$sizeField:I
                        return v0
                    """
                )
            }
        }

        // The feed states of the home family feed screens are registered where the
        // feed composable is called, with the list state and the feed type.
        val listFeedComposable = LatestFeedScreenFingerprint.instructionMatches[1].getMethodCalled()
        listFeedComposable.apply {
            val listParameters = parameterTypes.map { it.toString() }
            val lazyStateIndex = listParameters.indexOfFirst {
                it.startsWith("Landroidx/compose/foundation/lazy/")
            }
            val feedTypeIndex = listParameters.indexOf(FEED_TYPE_CLASS)

            addInstructions(
                0,
                """
                    move-object/from16 v0, p$lazyStateIndex
                    move-object/from16 v1, p$feedTypeIndex
                    invoke-static { v0, v1 }, $EXTENSION_CLASS->onFeedRegistered(Ljava/lang/Object;Ljava/lang/Object;)V
                """
            )
        }

        // The feed state of the search results is registered where the search screen
        // calls its feed composable, with the list state and the feed type.
        SearchFeedFingerprint.let {
            val call = it.instructionMatches[1]
            val callIndex = call.index
            val searchFeedCall = call.methodReference

            val stateParameter = searchFeedCall.parameterTypes.indexOfFirst { param ->
                param.startsWith("Landroidx/compose/foundation/lazy/")
            }
            val feedTypeParameter = searchFeedCall.parameterTypes.indexOf(FEED_TYPE_CLASS)
            if (stateParameter < 0 || feedTypeParameter < 0) {
                throw PatchException("No feed state or feed type parameter in $searchFeedCall")
            }

            val range = it.method.getInstruction<Instruction3rc>(callIndex)
            val startRegister = range.startRegister

            val stateRegister = startRegister + stateParameter
            val feedTypeRegister = startRegister + feedTypeParameter
            val highestRegister = if (stateRegister > feedTypeRegister) stateRegister else feedTypeRegister

            if (stateRegister < 16 && feedTypeRegister < 16) {
                it.method.addInstructions(
                    callIndex,
                    """
                        invoke-static { v$stateRegister, v$feedTypeRegister }, $EXTENSION_CLASS->onFeedRegistered(Ljava/lang/Object;Ljava/lang/Object;)V
                    """
                )
            } else {
                // The registers of the call are too high for the short form: the
                // arguments are moved to free registers first.
                val registerProvider = it.method.getFreeRegisterProvider(0, 2, highestRegister)
                val stateLocal = registerProvider.getFreeRegister()
                val feedTypeLocal = registerProvider.getFreeRegister()

                it.method.addInstructions(
                    callIndex,
                    """
                        move-object/from16 v$stateLocal, v$stateRegister
                        move-object/from16 v$feedTypeLocal, v$feedTypeRegister
                        invoke-static { v$stateLocal, v$feedTypeLocal }, $EXTENSION_CLASS->onFeedRegistered(Ljava/lang/Object;Ljava/lang/Object;)V
                    """
                )
            }
        }

        // endregion

        setExtensionIsPatchIncluded(EXTENSION_CLASS)
    }
}

/**
 * The search results screen, which calls the feed composable of the search feed.
 */
internal object SearchFeedFingerprint : Fingerprint(
    filters = listOf(
        string("search_screen_surface"),
        methodCall(
            definingClass = "Lcom/reddit/feeds/ui/composables/feed/",
            returnType = "V"
        )
    )
)

/**
 * The placement fields of the list feed item of this app version: the offset field
 * and the size field of the item, both of type int. The item class of 2026.37.0
 * stores the placement offset in its p field and the computed main axis size in its
 * q field, which was verified against the smali of exactly this version, and the
 * fields are validated before use.
 *
 * @param itemType The type of the list feed items.
 * @return The names of the offset and size fields.
 */
private fun itemPlacementFields(itemType: String): List<String> {
    val itemClass = mutableClassDefBy(itemType)
    val intFields = itemClass.fields.filter { it.type == "I" }.map { it.name }
    val required = listOf("p", "q")
    val missing = required.filterNot { it in intFields }
    if (missing.isNotEmpty()) {
        throw PatchException(
            "The item class $itemType has no int fields $missing: the placement fields " +
                    "p and q were verified for Reddit 2026.37.0 only"
        )
    }
    return required
}

/**
 * @param parameterIndex The 0-based index of a parameter of the method.
 * @return The register of the parameter, with the wide parameters before it counted,
 *         and this in register 0.
 */
private fun Method.registerOf(parameterIndex: Int): Int {
    var register = 1
    for (index in 0 until parameterIndex) {
        val type = parameterTypes[index]
        register += if (type == "J" || type == "D") 2 else 1
    }
    return register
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
