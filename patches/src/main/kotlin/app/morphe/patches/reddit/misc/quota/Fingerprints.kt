/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.patches.reddit.misc.quota

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.fieldAccess
import app.morphe.patcher.methodCall
import app.morphe.patcher.newInstance
import app.morphe.patcher.string
import com.android.tools.smali.dexlib2.Opcode

private const val ON_AUTO_REFRESH_FEED_CLASS = "Lcom/reddit/feeds/ui/events/OnAutoRefreshFeed;"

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
 * Runs when the home or following feed is shown again. If the app was in the background
 * longer than a server set timeout, it sends the event that reloads the feed and scrolls
 * it to the top.
 */
internal object AutoRefreshFeedFingerprint : Fingerprint(
    name = "invoke",
    returnType = "Ljava/lang/Object;",
    parameters = listOf(),
    filters = listOf(
        newInstance(ON_AUTO_REFRESH_FEED_CLASS),
        methodCall(
            definingClass = ON_AUTO_REFRESH_FEED_CLASS,
            name = "<init>"
        ),
        methodCall(name = "onEvent")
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
 * The main activity of the app.
 */
internal object MainActivityOnCreateFingerprint : Fingerprint(
    definingClass = "Lcom/reddit/launch/main/MainActivity;",
    name = "onCreate",
    returnType = "V",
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
