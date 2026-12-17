(ns babashka.mcp.script
  "The run_script tool: runs a file in a fresh bb process, the way a human
  would run what export_script wrote."
  (:require [babashka.mcp.progress :as progress]
            [babashka.mcp.tools :as tools]
            [babashka.process :as p]
            [clojure.java.io :as io]))

(defonce ^{:doc "Set by babashka.mcp.server: :bb-path, this bb's executable."}
  config
  (atom {}))

(def max-output-chars 20000)

(defn- truncate [s]
  (if (> (count s) max-output-chars)
    (str (subs s 0 max-output-chars) "\n... [truncated, " (- (count s) max-output-chars) " more chars]")
    s))

(defonce ^{:private true
           :doc "Processes run_script started that are still running, killed on shutdown."}
  running
  (atom #{}))

(defn kill-all!
  "Kills every process run_script started that is still running."
  []
  (doseq [proc @running]
    (try (p/destroy-tree proc) (catch Exception _ nil))))

(defn- pump
  "Copies stream into writer w on another thread as it arrives, keeping the
  first progress/max-buffer-chars and counting the rest in dropped. It
  reads to the end either way, so the process never blocks on a full pipe."
  [^java.io.InputStream stream ^java.io.Writer w dropped]
  (future
    (with-open [r (io/reader stream)]
      (let [buf (char-array 4096)]
        (loop [kept 0]
          (let [n (.read r buf)]
            (when (pos? n)
              (let [k (max 0 (min n (- progress/max-buffer-chars kept)))]
                (when (pos? k) (.write w buf 0 (int k)))
                (when (< k n) (swap! dropped + (- n k)))
                (recur (+ kept k))))))))))

(defn- run-script [{:keys [path args stdin timeout_ms]}]
  (let [timeout (long (or timeout_ms 60000))
        bb (or (:bb-path @config) "bb")
        start (System/currentTimeMillis)
        out-w (java.io.StringWriter.)
        err-w (java.io.StringWriter.)
        proc (p/process (into [bb (str path)] (map str) args) {:in (or stdin "")})
        _ (progress/release!)
        dropped (atom 0)
        ;; finished ones are pruned here too, should a call have thrown
        _ (swap! running #(conj (into #{} (filter p/alive?) %) proc))
        pumps [(pump (:out proc) out-w dropped) (pump (:err proc) err-w dropped)]
        seen-out (atom 0)
        seen-err (atom 0)
        job tools/*job*]
    ;; a background job streams through eval_status, and eval_cancel kills it
    (when job
      (swap! job assoc :out-w out-w :err-w err-w :form-at (constantly nil)
             :run-start (doto (promise) (deliver start))
             :cancel! #(p/destroy-tree proc)))
    (let [exit (loop [last-report start]
                 (let [left (- (+ start timeout) (System/currentTimeMillis))
                       r (deref proc (max 1 (min progress/interval-ms left)) ::pending)
                       t (System/currentTimeMillis)]
                   (cond
                     (not= ::pending r) (:exit r)
                     (>= (- t start) timeout) (do (p/destroy-tree proc) ::timeout)
                     ;; cancelled before :cancel! was in place
                     (some-> job deref :cancel-at) (do (p/destroy-tree proc) (recur t))
                     :else
                     (do (progress/report!
                          (- t start)
                          (str "running " (- t start) " ms"
                               (let [o (progress/new-output out-w seen-out)
                                     e (progress/new-output err-w seen-err)]
                                 (str (when (seq o) (str "\n" o))
                                      (when (seq e) (str "\n[stderr] " e))))))
                         (recur t)))))
          _ (swap! running disj proc)
          _ (doseq [f pumps] (deref f 2000 nil))
          ms (- (System/currentTimeMillis) start)
          out (str out-w)
          err (str err-w)
          killed? (or (= ::timeout exit) (some-> job deref :cancel-at))]
      ;; a nonzero exit is the script's answer, not a failed tool call
      {:error? (boolean killed?)
       :text (str (cond
                    (= ::timeout exit) (str "--- timed out after " ms " ms; the process was killed")
                    killed? (str "--- cancelled after " ms " ms; the process was killed")
                    (zero? exit) (str "--- exit 0, " ms " ms")
                    :else (str "--- exit " exit " (nonzero), " ms " ms"))
                  ", ran " path " in " (System/getProperty "user.dir") " ---"
                  (when (seq out) (str "\n--- stdout ---\n" (truncate out)))
                  (when (seq err) (str "\n--- stderr ---\n" (truncate err)))
                  (progress/dropped-note "output" @dropped))})))

(defn tool-run-script [args]
  (tools/background args
                    (str "run_script " (:path args))
                    run-script))

(def tools
  [{:name "run_script"
    :description "Run a script file in a fresh bb process, e.g. one export_script wrote. Returns the exit code (nonzero is a result, not a tool error), stdout and stderr."
    :inputSchema {:type "object"
                  :properties {:path {:type "string" :description "Relative to the server's working directory"}
                               :args {:type "array" :items {:type "string"}}
                               :stdin {:type "string"}
                               :timeout_ms {:type "integer" :description "Default 60000; 600000 in the background"}
                               :background {:type "boolean" :description "Return a job id at once; eval_status streams output, eval_cancel kills it"}}
                  :required ["path"]}
    :fn tool-run-script}])
