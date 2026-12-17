(ns babashka.mcp.script
  "The run_script tool: runs a file in a fresh bb process, the way a human
  would run what eject wrote."
  (:require [babashka.process :as p]
            [clojure.string :as str]))

(defonce ^{:doc "Set by babashka.mcp.server: :bb-path, this bb's executable."}
  config
  (atom {}))

(def max-output-chars 20000)

(defn- truncate [s]
  (if (> (count s) max-output-chars)
    (str (subs s 0 max-output-chars) "\n... [truncated, " (- (count s) max-output-chars) " more chars]")
    s))

(defn tool-run-script [{:keys [path args stdin timeout_ms]}]
  (let [timeout (long (or timeout_ms 60000))
        bb (or (:bb-path @config) "bb")
        start (System/currentTimeMillis)
        proc (p/process (into [bb (str path)] (map str) args)
                        {:in (or stdin "") :out :string :err :string})
        res (deref proc timeout ::timeout)
        ms (- (System/currentTimeMillis) start)]
    (if (= ::timeout res)
      (do (p/destroy-tree proc)
          {:error? true
           :text (str "Timed out after " ms " ms; the process was killed.")})
      (let [{:keys [exit out err]} res]
        {:error? (not (zero? exit))
         :text (str "--- exit " exit ", " ms " ms, ran " path " in " (System/getProperty "user.dir") " ---"
                    (when (seq out) (str "\n--- stdout ---\n" (truncate out)))
                    (when (seq err) (str "\n--- stderr ---\n" (truncate err))))}))))

(def tools
  [{:name "run_script"
    :description "Run a script file in a fresh bb process, e.g. one eject wrote. Returns the exit code, stdout and stderr."
    :inputSchema {:type "object"
                  :properties {:path {:type "string" :description "Relative to the server's working directory"}
                               :args {:type "array" :items {:type "string"}}
                               :stdin {:type "string"}
                               :timeout_ms {:type "integer" :description "Default 60000"}}
                  :required ["path"]}
    :fn tool-run-script}])
