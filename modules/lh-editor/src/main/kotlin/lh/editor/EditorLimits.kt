package lh.editor

/**
 * Thresholds that keep very large documents responsive. Everything is per-editor and changeable
 * at runtime via `CodeEditor.limits`.
 */
data class EditorLimits(
    /** Above this many chars syntax highlighting is switched off (plain mode). */
    val highlightMaxChars: Int = 30_000_000,
    /** Above this many chars folding is disabled. */
    val foldMaxChars: Int = 30_000_000,
    /** Lines longer than this are tokenized per visual-row segment instead of as a whole. */
    val maxHighlightLineLength: Int = 20_000,
    /** Up to this size fold ranges are computed synchronously; above it, in a background thread. */
    val syncFoldMaxChars: Int = 1_000_000,
    /** Up to this size `onTextChanged` fires synchronously; above it, it is debounced by [changeDebounceMs]. */
    val syncNotifyMaxChars: Int = 200_000,
    val changeDebounceMs: Int = 150,
    /** Max distinct lines kept in the token cache. */
    val tokenCacheEntries: Int = 4096,
)
