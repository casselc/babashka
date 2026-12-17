(ns babashka.mcp.progress
  "MCP progress notifications for long tool calls. The server binds
  *report* when the client sent a progressToken and can take notifications
  (stdio); tools call report! as they go. Without it, report! does nothing.")

(def ^:dynamic *report*
  "nil, or a function of [progress message] that sends one notification."
  nil)

(def interval-ms
  "How often a running tool reports."
  1000)

(def ^:private max-message-chars 2000)

(defn report!
  "Sends a progress notification: progress must grow between calls (elapsed
  ms works), message is shown to the user by clients that display progress."
  [progress message]
  (when-let [f *report*]
    (let [m (str message)]
      (f progress (if (> (count m) max-message-chars)
                    (str "..." (subs m (- (count m) max-message-chars)))
                    m)))))

(defn new-output
  "The text added to writer w since the last call, tracked in seen (an
  atom of the length already reported)."
  [^java.io.StringWriter w seen]
  (let [s (str w)
        from (min @seen (count s))]
    (reset! seen (count s))
    (subs s from)))
