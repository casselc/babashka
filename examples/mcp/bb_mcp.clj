#!/usr/bin/env bb

;; A Model Context Protocol (MCP) server for babashka, over stdio.
;;
;; It lets an agent find out what this bb binary offers, from the
;; docstrings, arglists and classes already inside it, and run code with
;; it. Start it with:
;;
;;   bb examples/mcp/bb_mcp.clj
;;
;; and register that command as a stdio MCP server in your client.
;; Messages are newline-delimited JSON-RPC 2.0 on stdin/stdout; anything
;; else the server says goes to stderr.

(ns bb-mcp
  (:require [babashka.classes :as classes]
            [babashka.nrepl.impl.sci :as nrepl-sci]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.pprint :as pprint]
            [clojure.repl :as repl]
            [clojure.string :as str]
            [orchard.apropos :as apropos]
            [rewrite-clj.node :as node]
            [rewrite-clj.parser :as parser]))

(def server-info {:name "babashka" :version (System/getProperty "babashka.version")})

(def supported-protocol-versions
  ["2025-11-25" "2025-06-18" "2025-03-26" "2024-11-05"])

(def max-output-chars 20000)

;;;; helpers

(defn- log [& xs]
  (binding [*out* *err*] (apply println "[bb-mcp]" xs)))

(defn- truncate [s]
  (let [s (str s)]
    (if (> (count s) max-output-chars)
      (str (subs s 0 max-output-chars)
           "\n... [truncated, " (- (count s) max-output-chars) " more chars]")
      s)))

(defn- query->regex
  "Case-insensitive pattern. The query is a regex when it compiles,
  otherwise it is matched literally."
  [q]
  (try (re-pattern (str "(?i)" q))
       (catch Exception _ (re-pattern (str "(?i)" (java.util.regex.Pattern/quote q))))))

(defn- first-line [s]
  (some-> s str/trim (str/split #"\n") first str/trim))

(defn- find-or-require-ns
  "The namespace named ns-str, loading it first when it is requirable
  but not loaded yet (bundled sources such as orchard.*, nrepl.*,
  clojure.spec.alpha, or namespaces on the classpath)."
  [ns-str]
  (let [sym (symbol ns-str)]
    (or (find-ns sym)
        (try (require sym) (find-ns sym)
             (catch Exception _ nil)))))

(defn- with-captured-output*
  "Runs f, returning {:value :out :err :error}. Output printed through
  *out* and *err* is captured so it can never reach the protocol stream."
  [f]
  (let [out (java.io.StringWriter.)
        err (java.io.StringWriter.)
        res (binding [*out* out *err* err]
              (try {:value (f)}
                   (catch Throwable e {:error e})))]
    (assoc res :out (str out) :err (str err))))

(defn- with-timeout
  "Runs f on another thread. Returns its result, or ::timeout after ms."
  [ms f]
  (let [fut (future (f))
        res (deref fut ms ::timeout)]
    (when (= ::timeout res) (future-cancel fut))
    res))

;;;; tool implementations; each returns a string

(defn- format-var-entry [{:keys [name doc type]}]
  (str name (when type (str " [" (clojure.core/name type) "]"))
       (when-let [d (first-line doc)] (str "\n    " d))))

(defn- search-vars [{:keys [query ns search-docs limit]}]
  (let [nss (when ns
              (if-let [n (find-or-require-ns ns)]
                [n]
                (throw (ex-info (str "No namespace " ns) {}))))]
    (if search-docs
      (->> (apropos/find-symbols
            {:var-query (cond-> {:search (query->regex query) :search-property :doc}
                          nss (assoc :ns-query {:exactly nss}))})
           (take (or limit 50)))
      ;; match the name without its namespace, so "^split" finds
      ;; clojure.string/split; a query containing "/" matches the full name
      (let [re (query->regex query)
            match-on (if (str/includes? query "/")
                       str
                       #(let [s (str %)] (subs s (inc (or (str/index-of s "/") -1)))))]
        (->> (apropos/find-symbols
              {:var-query (cond-> {:search #"" :search-property :name}
                            nss (assoc :ns-query {:exactly nss}))})
             (filter #(re-find re (match-on (:name %))))
             (take (or limit 50)))))))

(defn tool-apropos [{:keys [query ns search_docs limit]}]
  (let [rs (search-vars {:query query :ns ns :search-docs search_docs :limit limit})]
    (if (seq rs)
      (str/join "\n" (map format-var-entry rs))
      (str "No vars match " (pr-str query)
           (when ns (str " in " ns)) "."
           (when-not search_docs " Try search_docs=true, or find_doc.")))))

(defn tool-find-doc [{:keys [query limit]}]
  (let [rs (search-vars {:query query :search-docs true :limit (or limit 25)})]
    (if (seq rs)
      (->> rs
           (map (fn [{:keys [name] :as r}]
                  (let [m (nrepl-sci/lookup (str name) "user")]
                    (str "-------------------------\n" name
                         (when (:arglists m) (str "\n" (pr-str (:arglists m))))
                         (when (:macro m) "\nMacro")
                         "\n  " (or (:doc m) (:doc r))))))
           (str/join "\n"))
      (str "No docstring matches " (pr-str query) "."))))

(defn- class-doc [^Class c]
  (let [methods (->> (.getMethods c)
                     (remove #(= Object (.getDeclaringClass ^java.lang.reflect.Method %)))
                     (map (fn [^java.lang.reflect.Method m]
                            (str (when (java.lang.reflect.Modifier/isStatic (.getModifiers m)) "static ")
                                 (.getSimpleName (.getReturnType m)) " "
                                 (.getName m) "("
                                 (str/join ", " (map #(.getSimpleName ^Class %) (.getParameterTypes m)))
                                 ")")))
                     distinct sort)
        ctors (->> (.getConstructors c)
                   (map (fn [^java.lang.reflect.Constructor k]
                          (str (.getSimpleName c) "("
                               (str/join ", " (map #(.getSimpleName ^Class %) (.getParameterTypes k)))
                               ")")))
                   distinct sort)
        fields (->> (.getFields c) (map #(.getName ^java.lang.reflect.Field %)) sort)]
    (str "Class " (.getName c)
         (when-let [s (.getSuperclass c)] (str "\nextends " (.getName s)))
         (when (seq (.getInterfaces c))
           (str "\nimplements " (str/join ", " (map #(.getName ^Class %) (.getInterfaces c)))))
         "\n\nThis class is available in babashka. Member lists come from"
         " reflection and may be incomplete."
         (when (seq ctors) (str "\n\nConstructors:\n  " (str/join "\n  " ctors)))
         (when (seq fields) (str "\n\nFields:\n  " (str/join "\n  " fields)))
         (when (seq methods) (str "\n\nMethods:\n  " (str/join "\n  " methods))))))

(defn- ns-doc [the-ns]
  (let [publics (ns-publics the-ns)]
    (str "Namespace " (ns-name the-ns)
         (when-let [d (:doc (meta the-ns))] (str "\n  " d))
         "\n\n" (count publics) " public vars: "
         (str/join " " (sort (keys publics)))
         "\n\nUse ns_publics for one-line docs of each.")))

(defn tool-doc [{:keys [symbol ns]}]
  (let [ns (or ns "user")
        sym (clojure.core/symbol symbol)
        ;; a qualified symbol may name a namespace that is not loaded yet
        _ (when-let [q (namespace sym)] (find-or-require-ns q))
        m (nrepl-sci/lookup symbol ns)
        resolved (when-not m (try (ns-resolve (find-or-require-ns ns) sym) (catch Exception _ nil)))]
    (cond
      m
      (str (when (:ns m) (str (:ns m) "/")) (:name m)
           (when (:special-form m) "\nSpecial Form")
           (when (:macro m) "\nMacro")
           (when-let [a (:arglists m)] (str "\n" (pr-str a)))
           (when-let [f (:forms m)] (str "\n" (pr-str f)))
           (when-let [a (:added m)] (str "\nAdded in " a))
           (when (:deprecated m) (str "\nDeprecated " (:deprecated m)))
           "\n  " (or (:doc m) "(no docstring)")
           (when (:file m) (str "\nDefined at " (:file m) (when (:line m) (str ":" (:line m))))))

      (class? resolved) (class-doc resolved)

      (find-or-require-ns symbol) (ns-doc (find-or-require-ns symbol))

      :else
      (str "Nothing found for " symbol " (resolved in " ns ")."
           " Try apropos or search."))))

(defn- bundled-source-fn
  "Source of a var whose :file is a resource: URL inside the binary, as
  for bundled namespaces like orchard.* (stored gzipped). source-fn does
  not read these."
  [{:keys [file line]}]
  (when (and (string? file) (str/starts-with? file "resource:") line)
    (when-let [text (or (try (slurp (java.util.zip.GZIPInputStream.
                                     (io/input-stream (java.net.URL. (str file ".gz")))))
                             (catch Exception _ nil))
                        (try (slurp (java.net.URL. file)) (catch Exception _ nil)))]
      (let [from-line (->> (str/split-lines text) (drop (dec line)) (str/join "\n"))]
        (some-> (parser/parse-string from-line) node/string)))))

(defn tool-source [{:keys [symbol timeout_ms]}]
  (let [sym (clojure.core/symbol symbol)
        _ (when-let [q (namespace sym)] (find-or-require-ns q))
        v (resolve sym)
        m (meta v)
        res (or (when (= "NO_SOURCE_PATH" (:file m)) ::eval-defined)
                (when-let [s (bundled-source-fn m)] {:value s})
                (with-timeout (or timeout_ms 60000)
                  #(with-captured-output* (fn [] (repl/source-fn sym)))))]
    (cond
      (nil? v) (str "Could not resolve " symbol ". Qualify it, e.g. clojure.string/join.")
      (= ::eval-defined res) (str symbol " was defined with eval in this session; its source is not kept.")
      (= ::timeout res)
      (str "Timed out looking up the source of " symbol "."
           (when (:file m) (str " It is defined at " (:file m) ":" (:line m) ".")))
      (:value res) (:value res)
      :else
      (str "No source found for " symbol "."
           (when (:file m) (str " It is defined at " (:file m) ":" (:line m) "."))
           (when (:sci/built-in m)
             (str " Built-in sources are not inside the bb binary: bb fetches"
                  " the matching library jars from Maven (needs network and"
                  " ~/.m2), and that failed here."))
           (when-let [e (or (:error res) (not-empty (:err res)))]
             (str "\n" (if (instance? Throwable e) (ex-message e) (str/trim e))))))))

(defn tool-list-namespaces [{:keys [filter]}]
  (let [re (when filter (query->regex filter))
        nss (->> (all-ns)
                 (map (fn [n] [(str (ns-name n)) (first-line (:doc (meta n)))]))
                 (clojure.core/filter #(or (nil? re) (re-find re (first %))))
                 (sort-by first))]
    (str (count nss) " loaded namespaces"
         (when filter (str " matching " (pr-str filter))) ":\n"
         (str/join "\n" (map (fn [[n d]] (str n (when d (str " - " d)))) nss))
         "\n\nNot listed but requirable on demand: bundled sources such as"
         " clojure.spec.alpha, clojure.tools.deps, nrepl.*, cider.nrepl.*, orchard.*,"
         " and namespaces on the classpath. doc and ns_publics load them when named.")))

(defn tool-ns-publics [{:keys [ns filter]}]
  (if-let [n (find-or-require-ns ns)]
    (let [re (when filter (query->regex filter))
          vs (->> (ns-publics n)
                  (clojure.core/filter #(or (nil? re) (re-find re (str (key %)))))
                  (sort-by key))]
      (str (ns-name n) (when-let [d (first-line (:doc (meta n)))] (str " - " d))
           "\n" (count vs) " public vars:\n"
           (str/join "\n"
                     (for [[s v] vs
                           :let [m (meta v)]]
                       (str s
                            (when (:macro m) " [macro]")
                            (when-let [a (:arglists m)] (str " " (pr-str a)))
                            (when-let [d (first-line (:doc m))] (str "\n    " d)))))))
    (str "No namespace " ns " is loaded or requirable.")))

(defn- class-names []
  (map #(.getName ^Class %) (classes/all-classes)))

(defn tool-list-classes [{:keys [filter limit]}]
  (let [re (when filter (query->regex filter))
        cs (->> (class-names)
                (clojure.core/filter #(or (nil? re) (re-find re %)))
                sort)
        shown (take (or limit 200) cs)]
    (str (count cs) " classes" (when filter (str " matching " (pr-str filter)))
         (when (< (count shown) (count cs)) (str ", showing " (count shown)))
         ":\n" (str/join "\n" shown))))

(defn tool-complete [{:keys [prefix ns]}]
  (let [cs (binding [*ns* (or (some-> ns find-or-require-ns) (find-ns 'user))]
             (:completions (nrepl-sci/completions prefix)))]
    (if (seq cs)
      (str/join "\n" (for [{:keys [candidate type ns]} (take 100 cs)]
                       (str candidate (when type (str " [" (name type) "]"))
                            (when ns (str " (" ns ")")))))
      (str "No completions for " (pr-str prefix) "."))))

(defn tool-search [{:keys [query limit]}]
  (let [limit (or limit 20)
        re (query->regex query)
        nss (->> (all-ns) (map ns-name) (map str) (filter #(re-find re %)) sort (take limit))
        by-name (search-vars {:query query :limit limit})
        names (set (map :name by-name))
        by-doc (->> (search-vars {:query query :search-docs true :limit (* 2 limit)})
                    (remove #(names (:name %)))
                    (take limit))
        cls (->> (class-names) (filter #(re-find re %)) sort (take limit))
        section (fn [title xs f]
                  (when (seq xs)
                    (str "## " title "\n" (str/join "\n" (map f xs)))))
        out (->> [(section "Namespaces" nss identity)
                  (section "Vars by name" by-name format-var-entry)
                  (section "Vars by docstring" by-doc format-var-entry)
                  (section "Classes" cls identity)]
                 (remove nil?))]
    (if (seq out)
      (str (str/join "\n\n" out)
           "\n\nUse doc for details on any of these.")
      (str "Nothing matches " (pr-str query) "."))))

(defonce eval-ns (create-ns 'user))

(defn tool-eval [{:keys [code ns timeout_ms]}]
  (let [target (or (some-> ns find-or-require-ns) eval-ns)
        res (with-timeout (or timeout_ms 30000)
              #(with-captured-output*
                 (fn []
                   ;; without this, vars defined here would claim this script as their file
                   (binding [*ns* target *file* "NO_SOURCE_PATH"]
                     (let [v (load-string code)]
                       (binding [*print-length* 100 *print-level* 10]
                         (let [s (pr-str v)]
                           (if (< (count s) 100) s (with-out-str (pprint/pprint v))))))))))]
    (if (= ::timeout res)
      {:error? true
       :text (str "Timed out after " (or timeout_ms 30000) " ms. The evaluation was"
                  " cancelled, but a busy loop may keep running in the background.")}
      (let [{:keys [value out err error]} res]
        {:error? (boolean error)
         :text (truncate
                (str (when (seq out) (str "--- stdout ---\n" out "\n"))
                     (when (seq err) (str "--- stderr ---\n" err "\n"))
                     (if error
                       (str "--- exception ---\n"
                            (.getName (class error)) ": " (ex-message error)
                            (when-let [d (not-empty (ex-data error))]
                              (str "\n" (pr-str (dissoc d :sci.impl/callstack)))))
                       (str "--- value ---\n" (str/trimr value)))))}))))

;;;; tool table

(def tools
  [{:name "search"
    :description "Catch-all search over what this babashka binary offers: loaded namespaces, var names, var docstrings and Java classes. Start here when you do not know where something lives. The query is a case-insensitive regex (or literal text)."
    :inputSchema {:type "object"
                  :properties {:query {:type "string" :description "Regex or text, e.g. \"json\" or \"parse.*date\""}
                               :limit {:type "integer" :description "Max results per section (default 20)"}}
                  :required ["query"]}
    :fn tool-search}
   {:name "apropos"
    :description "Find vars whose name matches a case-insensitive regex, across all loaded namespaces or one namespace. Returns qualified names, kind and the first docstring line."
    :inputSchema {:type "object"
                  :properties {:query {:type "string"}
                               :ns {:type "string" :description "Restrict to this namespace"}
                               :search_docs {:type "boolean" :description "Match docstrings instead of names"}
                               :limit {:type "integer" :description "Default 50"}}
                  :required ["query"]}
    :fn tool-apropos}
   {:name "find_doc"
    :description "Like clojure.repl/find-doc: full documentation of every var whose docstring matches a case-insensitive regex."
    :inputSchema {:type "object"
                  :properties {:query {:type "string"}
                               :limit {:type "integer" :description "Default 25"}}
                  :required ["query"]}
    :fn tool-find-doc}
   {:name "doc"
    :description "Documentation for a var, special form, macro, namespace or Java class. For a var: arglists, docstring and where it is defined. For a namespace: its docstring and public vars. For a class: constructors, fields and methods. Namespaces that are bundled but not loaded are required first."
    :inputSchema {:type "object"
                  :properties {:symbol {:type "string" :description "e.g. clojure.string/split, babashka.fs, java.time.Instant, str/join"}
                               :ns {:type "string" :description "Namespace to resolve unqualified or aliased symbols in (default user)"}}
                  :required ["symbol"]}
    :fn tool-doc}
   {:name "source"
    :description "Source code of a var (clojure.repl/source-fn). Works offline for code loaded from files and for bundled sources. For built-in vars bb downloads the matching library jars from Maven, which needs network access; otherwise the definition's file and line are returned."
    :inputSchema {:type "object"
                  :properties {:symbol {:type "string" :description "Qualified symbol, e.g. babashka.fs/glob"}
                               :timeout_ms {:type "integer" :description "Default 60000"}}
                  :required ["symbol"]}
    :fn tool-source}
   {:name "list_namespaces"
    :description "All loaded namespaces with the first line of their docstring, optionally filtered by a regex."
    :inputSchema {:type "object"
                  :properties {:filter {:type "string"}}}
    :fn tool-list-namespaces}
   {:name "ns_publics"
    :description "Public vars of a namespace with arglists and the first docstring line, optionally filtered by a regex on the var name."
    :inputSchema {:type "object"
                  :properties {:ns {:type "string"}
                               :filter {:type "string"}}
                  :required ["ns"]}
    :fn tool-ns-publics}
   {:name "list_classes"
    :description "Java classes babashka supports (babashka.classes/all-classes), optionally filtered by a regex. Only these classes can be used from bb code."
    :inputSchema {:type "object"
                  :properties {:filter {:type "string" :description "e.g. \"java.time\" or \"Http\""}
                               :limit {:type "integer" :description "Default 200"}}}
    :fn tool-list-classes}
   {:name "complete"
    :description "REPL completions for a prefix: vars, namespaces, aliases, classes and keywords, as the bb nREPL server offers them."
    :inputSchema {:type "object"
                  :properties {:prefix {:type "string" :description "e.g. \"str/sp\", \"babashka.fs/gl\", \"java.time.\""}
                               :ns {:type "string" :description "Namespace whose aliases apply (default user)"}}
                  :required ["prefix"]}
    :fn tool-complete}
   {:name "eval"
    :description "Evaluate Clojure code with babashka and return the value (pretty printed) plus captured stdout and stderr. State persists between calls: defs, requires and aliases stay in the namespace (default user). Use it to try things out or to do work with bb's libraries (babashka.fs, babashka.process, babashka.http-client, cheshire, etc). Code runs with the same permissions as this server."
    :inputSchema {:type "object"
                  :properties {:code {:type "string" :description "One or more Clojure forms; the value of the last is returned"}
                               :ns {:type "string" :description "Namespace to evaluate in (default user)"}
                               :timeout_ms {:type "integer" :description "Default 30000"}}
                  :required ["code"]}
    :fn tool-eval}])

(def tools-by-name (into {} (map (juxt :name identity)) tools))

;;;; JSON-RPC

(defn- result [id r] {:jsonrpc "2.0" :id id :result r})
(defn- error [id code msg] {:jsonrpc "2.0" :id id :error {:code code :message msg}})

(defn- call-tool [{:keys [name arguments]}]
  (if-let [{f :fn schema :inputSchema} (tools-by-name name)]
    (let [args (or arguments {})
          missing (remove #(contains? args (keyword %)) (:required schema))]
      (if (seq missing)
        {:content [{:type "text" :text (str "Missing required argument(s): " (str/join ", " missing))}]
         :isError true}
        (let [res (with-captured-output* #(f args))
              v (:value res)]
          (cond
            (:error res)
            {:content [{:type "text" :text (str "Error: " (ex-message (:error res)))}]
             :isError true}

            (map? v)
            {:content [{:type "text" :text (:text v)}] :isError (:error? v)}

            :else
            {:content [{:type "text" :text (truncate v)}] :isError false}))))
    ::unknown-tool))

(defn handle [{:keys [id method params] :as _msg}]
  (case method
    "initialize"
    (let [requested (:protocolVersion params)]
      (result id {:protocolVersion (if (some #{requested} supported-protocol-versions)
                                     requested
                                     (first supported-protocol-versions))
                  :capabilities {:tools {:listChanged false}}
                  :serverInfo server-info
                  :instructions (str "Tools to discover and use what this babashka (bb) binary"
                                     " offers. Use search, apropos and doc to find functions and"
                                     " classes from their docstrings, then eval to run Clojure"
                                     " code with them.")}))
    "ping" (result id {})
    "tools/list" (result id {:tools (mapv #(dissoc % :fn) tools)})
    "tools/call" (let [r (call-tool params)]
                   (if (= ::unknown-tool r)
                     (error id -32602 (str "Unknown tool: " (:name params)))
                     (result id r)))
    ;; notifications (no id) need no answer
    (when id (error id -32601 (str "Method not found: " method)))))

(defn -main [& _]
  (let [stdout *out*
        send! (fn [m]
                (binding [*out* stdout]
                  (println (json/generate-string m))
                  (flush)))]
    (log "babashka" (:version server-info) "MCP server ready on stdio")
    (doseq [line (line-seq (java.io.BufferedReader. *in*))
            :when (not (str/blank? line))]
      (let [msg (try (json/parse-string line true)
                     (catch Exception _ ::parse-error))]
        (cond
          (= ::parse-error msg) (send! (error nil -32700 "Parse error"))
          (sequential? msg) (send! (error nil -32600 "Batches are not supported"))
          :else
          (when-let [response (try (handle msg)
                                   (catch Throwable e
                                     (log "error handling" (:method msg) (ex-message e))
                                     (when (:id msg) (error (:id msg) -32603 (ex-message e)))))]
            (send! response)))))))

(when (= *file* (System/getProperty "babashka.file"))
  (-main))
