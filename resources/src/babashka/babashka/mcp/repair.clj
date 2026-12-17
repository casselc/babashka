(ns babashka.mcp.repair
  "Repairs unbalanced delimiters in code an agent sends to an eval tool.
  Only code that fails to read because of a delimiter is touched; it is
  run through parinfer's indent mode, which trusts the indentation, and
  the tool says what it ran instead."
  (:require [babashka.mcp.parinferish :as parinfer]
            [edamame.core :as e]))

(defonce ^{:doc "Turned off by bb mcp --no-repair."} enabled? (atom true))

(def ^:private read-opts
  {:all true
   :read-cond :preserve
   :auto-resolve (constantly 'user)
   :readers (fn [_] identity)})

(defn- read-error [code]
  (try (e/parse-string-all code read-opts) nil
       (catch Exception ex ex)))

(defn repair
  "{:code fixed :error reader-message} when code fails to read because of
  a delimiter and indent mode makes it readable, else nil."
  [code]
  (when @enabled?
    (when-let [ex (read-error code)]
      (when (contains? (ex-data ex) :edamame/expected-delimiter)
        (let [fixed (try (parinfer/flatten (parinfer/parse code {:mode :indent}))
                         (catch Exception _ nil))]
          (when (and fixed (not= fixed code) (nil? (read-error fixed)))
            {:code fixed :error (ex-message ex)}))))))

(defn note [{:keys [code error]}]
  (str "--- delimiters repaired ---\n" error
       "\nRead the indentation as intended and ran:\n" code "\n"))
