package com.reddit.domain.model;

import com.reddit.domain.model.RichTextResponse;

import java.util.List;

@SuppressWarnings("unused")
public final class Comment extends IComment {
    public String getKindWithId() {
        throw new UnsupportedOperationException("Stub");
    }

    public boolean getCollapsed() {
        throw new UnsupportedOperationException("Stub");
    }

    public String getAuthor() {
        throw new UnsupportedOperationException("Stub");
    }

    public AccountType getAccountType() {
        throw new UnsupportedOperationException("Stub");
    }

    public boolean getStickied() {
        throw new UnsupportedOperationException("Stub");
    }

    public String getBody() {
        throw new UnsupportedOperationException("Stub");
    }

    public List<Comment> getReplies() {
        throw new UnsupportedOperationException("Stub");
    }

    public int getDepth() {
        throw new UnsupportedOperationException("Stub");
    }

    public String getSubreddit() {
        throw new UnsupportedOperationException("Stub");
    }

    public String getLinkTitle() {
        throw new UnsupportedOperationException("Stub");
    }

    public String getLinkUrl() {
        throw new UnsupportedOperationException("Stub");
    }

    public String getParentKindWithId() {
        throw new UnsupportedOperationException("Stub");
    }

    public String getLinkKindWithId() {
        throw new UnsupportedOperationException("Stub");
    }

    public RichTextResponse getRtjson() {
        throw new UnsupportedOperationException("Stub");
    }

    /**
     * Added during patching by the Remember collapsed comments and AutoModerator comments patches.
     */
    public void patch_setCollapsed(boolean collapsed) {
        throw new UnsupportedOperationException("Stub");
    }

    /**
     * Copy of the original getCollapsed(), added during patching by the Remember collapsed comments patch.
     */
    public boolean patch_getRawCollapsed() {
        throw new UnsupportedOperationException("Stub");
    }
}
