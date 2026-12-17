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

(def max-buffer-chars
  "The most output kept per stream of one evaluation or script."
  1000000)

(defn capped-writer
  "A Writer that appends to the StringWriter sw until it holds
  max-buffer-chars, then drops the rest, adding the count to dropped."
  [^java.io.StringWriter sw dropped]
  (let [kept (atom 0)
        put (fn [^String s]
              (let [room (- max-buffer-chars @kept)
                    n (count s)]
                (if (<= n room)
                  (do (.write sw s) (swap! kept + n))
                  (do (when (pos? room) (.write sw (subs s 0 room)) (swap! kept + room))
                      (swap! dropped + (- n (max room 0)))))))]
    (proxy [java.io.Writer] []
      (write
        ([x] (cond (string? x) (put x)
                   (integer? x) (put (str (char x)))
                   :else (put (String. ^chars x))))
        ([x off len]
         (if (string? x)
           (put (subs x off (+ off len)))
           (put (String. ^chars x (int off) (int len))))))
      (flush [])
      (close []))))

(defn dropped-note
  "A line saying how much output was dropped, or nil."
  [what n]
  (when (pos? n)
    (str "\n[" n " more chars of " what " were not kept: the server keeps "
         max-buffer-chars " per stream]")))

(def ^:dynamic *started*
  "nil, or a promise the server waits on before reading the next request.
  A tool delivers it (release!) once later requests can no longer overtake
  it, e.g. when it holds its environment's lock, so requests keep their
  order while a long one runs alongside the rest."
  nil)

(defn release!
  "Lets the server go on to the next request while this one runs."
  []
  (some-> *started* (deliver true)))
