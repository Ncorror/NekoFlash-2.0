// Termux v0.118.3 (Apache-2.0). NekoFlash: normalized whitespace; see THIRD_PARTY_NOTICES.md.
package com.termux.terminal;

/** NekoFlash adaptation: remove callbacks for the unused Termux process manager. */
public interface TerminalSessionClient {
    default void onTerminalCursorStateChange(boolean state) {}
    default Integer getTerminalCursorStyle() { return null; }
    default void logError(String tag, String message) {}
    default void logWarn(String tag, String message) {}
    default void logInfo(String tag, String message) {}
    default void logDebug(String tag, String message) {}
    default void logVerbose(String tag, String message) {}
}
