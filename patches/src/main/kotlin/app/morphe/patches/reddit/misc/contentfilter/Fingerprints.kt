/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.patches.reddit.misc.contentfilter

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.InstructionLocation.MatchAfterImmediately
import app.morphe.patcher.InstructionLocation.MatchAfterWithin
import app.morphe.patcher.fieldAccess
import app.morphe.patcher.methodCall
import app.morphe.patcher.string
import com.android.tools.smali.dexlib2.Opcode

/**
 * The processor of modern feed pages. The first parameter is the feed type, the
 * second parameter is the elements of the page.
 */
internal object FeedElementProcessorFingerprint : Fingerprint(
    returnType = "Lkotlin/Pair;",
    parameters = listOf(
        "Lcom/reddit/feeds/data/FeedType;",
        "Ljava/util/List;",
        "Ljava/util/List;"
    ),
    filters = listOf(
        methodCall(
            smali = "Lkotlin/Pair;-><init>(Ljava/lang/Object;Ljava/lang/Object;)V"
        )
    )
)

/**
 * The main constructor of the post model, the only one that sets the url.
 */
internal object LinkConstructorFingerprint : Fingerprint(
    definingClass = "Lcom/reddit/domain/model/Link;",
    name = "<init>",
    returnType = "V",
    filters = listOf(
        fieldAccess(
            opcode = Opcode.IPUT_OBJECT,
            definingClass = "Lcom/reddit/domain/model/Link;",
            name = "url",
            type = "Ljava/lang/String;"
        )
    )
)

/**
 * The NSFW getter of the post model. Its body is replaced, so posts that the filter
 * hides are reported as NSFW to the app, which blurs them and offers its native
 * tap to view.
 */
internal object LinkGetOver18Fingerprint : Fingerprint(
    definingClass = "Lcom/reddit/domain/model/Link;",
    name = "getOver18",
    returnType = "Z",
    parameters = listOf()
)

/**
 * Constructor of the comments loaded for a post. Every comment load goes through it,
 * before Reddit builds its comment tree.
 */
internal object CommentsResultConstructorFingerprint : Fingerprint(
    definingClass = "Lcom/reddit/domain/model/CommentsResultWithSource;",
    name = "<init>",
    returnType = "V",
    filters = listOf(
        fieldAccess(
            opcode = Opcode.IPUT_OBJECT,
            definingClass = "this",
            name = "comments",
            type = "Ljava/util/List;"
        )
    )
)

/**
 * A toString method of a feed post title element, used to find the base class of all
 * feed elements, which has a public link id method.
 */
internal object PostTitleElementToStringFingerprint : Fingerprint(
    name = "toString",
    parameters = listOf(),
    returnType = "Ljava/lang/String;",
    filters = listOf(
        string("PostTitleElement(linkId=")
    )
)

/**
 * The public link id method of the base class of all feed elements, which is the
 * superclass of [PostTitleElementToStringFingerprint].
 */
internal object FeedElementGetLinkIdFingerprint : Fingerprint(
    definingClass = { PostTitleElementToStringFingerprint.originalClassDef.superclass!! },
    name = "getLinkId",
    returnType = { "Ljava/lang/String;" },
    parameters = { emptyList() }
)

/**
 * Fields that the constructor of every feed element sets first:
 * link id, unique id, promoted and identifier.
 */
private fun feedElementFieldFilters() = listOf(
    fieldAccess(
        opcode = Opcode.IPUT_OBJECT,
        definingClass = "this",
        type = "Ljava/lang/String;"
    ),
    fieldAccess(
        opcode = Opcode.IPUT_OBJECT,
        definingClass = "this",
        type = "Ljava/lang/String;",
        location = MatchAfterImmediately()
    ),
    fieldAccess(
        opcode = Opcode.IPUT_BOOLEAN,
        definingClass = "this",
        location = MatchAfterImmediately()
    ),
    fieldAccess(
        opcode = Opcode.IPUT_OBJECT,
        definingClass = "this",
        location = MatchAfterImmediately()
    )
)

internal object PostTitleElementConstructorFingerprint : Fingerprint(
    classFingerprint = PostTitleElementToStringFingerprint,
    name = "<init>",
    filters = feedElementFieldFilters() + listOf(
        // Title. The keyword filter patch injects instructions after the text
        // fields before this patch matches, so the following fields are matched
        // within a small window instead of immediately after.
        fieldAccess(
            opcode = Opcode.IPUT_OBJECT,
            definingClass = "this",
            type = "Ljava/lang/String;",
            location = MatchAfterWithin(4)
        ),
        // Translated title.
        fieldAccess(
            opcode = Opcode.IPUT_OBJECT,
            definingClass = "this",
            type = "Ljava/lang/String;",
            location = MatchAfterWithin(4)
        )
    )
)

private object PreviewTextElementToStringFingerprint : Fingerprint(
    name = "toString",
    parameters = listOf(),
    returnType = "Ljava/lang/String;",
    filters = listOf(
        string("PreviewTextElement(linkId=")
    )
)

internal object PreviewTextElementConstructorFingerprint : Fingerprint(
    classFingerprint = PreviewTextElementToStringFingerprint,
    name = "<init>",
    filters = feedElementFieldFilters() + listOf(
        // Text.
        fieldAccess(
            opcode = Opcode.IPUT_OBJECT,
            definingClass = "this",
            type = "Ljava/lang/String;",
            location = MatchAfterWithin(4)
        ),
        // Number of lines.
        fieldAccess(
            opcode = Opcode.IPUT,
            definingClass = "this",
            location = MatchAfterWithin(4)
        ),
        // Is read.
        fieldAccess(
            opcode = Opcode.IPUT_BOOLEAN,
            definingClass = "this",
            location = MatchAfterWithin(4)
        ),
        // Translated text.
        fieldAccess(
            opcode = Opcode.IPUT_OBJECT,
            definingClass = "this",
            type = "Ljava/lang/String;",
            location = MatchAfterWithin(4)
        )
    )
)

private object RichTextElementToStringFingerprint : Fingerprint(
    name = "toString",
    parameters = listOf(),
    returnType = "Ljava/lang/String;",
    filters = listOf(
        string("RichTextElement(linkId=")
    )
)

internal object RichTextElementConstructorFingerprint : Fingerprint(
    classFingerprint = RichTextElementToStringFingerprint,
    name = "<init>",
    filters = feedElementFieldFilters() + listOf(
        // Rich text JSON.
        fieldAccess(
            opcode = Opcode.IPUT_OBJECT,
            definingClass = "this",
            type = "Ljava/lang/String;",
            location = MatchAfterWithin(4)
        )
    )
)
