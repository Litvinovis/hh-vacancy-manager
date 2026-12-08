package com.hh.gui.model;

/**
 * A comment under a post in OUR OWN VK community, classified for spam by
 * VkCommentModerationService. Phase 1 is dry-run: the row only records the verdict
 * and the admin's manual decision (status); nothing is deleted or banned from here.
 * Ham rows are kept too — they deduplicate comments so a scan never burns AI tokens
 * on the same comment twice.
 */
public class VkCommentFinding {
    public static final String STATUS_NEW = "new";
    public static final String STATUS_CONFIRMED_SPAM = "confirmed_spam";
    public static final String STATUS_NOT_SPAM = "not_spam";

    public static final String VERDICT_SPAM = "spam";
    public static final String VERDICT_HAM = "ham";
    public static final String VERDICT_UNKNOWN = "unknown";

    private Long id;
    private long commentId;
    private String postId;
    private String postLink;
    private String commentLink;
    private long authorId;
    private String authorLink;
    private String text;
    private String verdict = VERDICT_UNKNOWN;
    private double confidence;
    private String reason = "";
    private String status = STATUS_NEW;
    private String actionStatus;
    private String actionError;
    private String actedAt;
    private String createdAt;
    private String updatedAt;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }

    public long getCommentId() { return commentId; }
    public void setCommentId(long commentId) { this.commentId = commentId; }

    public String getPostId() { return postId; }
    public void setPostId(String postId) { this.postId = postId; }

    public String getPostLink() { return postLink; }
    public void setPostLink(String postLink) { this.postLink = postLink; }

    public String getCommentLink() { return commentLink; }
    public void setCommentLink(String commentLink) { this.commentLink = commentLink; }

    public long getAuthorId() { return authorId; }
    public void setAuthorId(long authorId) { this.authorId = authorId; }

    public String getAuthorLink() { return authorLink; }
    public void setAuthorLink(String authorLink) { this.authorLink = authorLink; }

    public String getText() { return text; }
    public void setText(String text) { this.text = text; }

    public String getVerdict() { return verdict; }
    public void setVerdict(String verdict) { this.verdict = verdict; }

    public double getConfidence() { return confidence; }
    public void setConfidence(double confidence) { this.confidence = confidence; }

    public String getReason() { return reason; }
    public void setReason(String reason) { this.reason = reason; }

    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }

    public String getActionStatus() { return actionStatus; }
    public void setActionStatus(String actionStatus) { this.actionStatus = actionStatus; }

    public String getActionError() { return actionError; }
    public void setActionError(String actionError) { this.actionError = actionError; }

    public String getActedAt() { return actedAt; }
    public void setActedAt(String actedAt) { this.actedAt = actedAt; }

    public String getCreatedAt() { return createdAt; }
    public void setCreatedAt(String createdAt) { this.createdAt = createdAt; }

    public String getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(String updatedAt) { this.updatedAt = updatedAt; }
}