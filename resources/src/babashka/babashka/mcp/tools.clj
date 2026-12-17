(ns babashka.mcp.tools
  "The tools `bb mcp` offers. Each entry of `tools` holds :name, :description, :inputSchema and :fn, a
  function of the arguments map (keyword keys) that returns a string, or a
  map of :text and :error?. babashka.mcp.server knows nothing else about
  them, so tools can be added or swapped here without touching the
  protocol code."
  (:require [babashka.classes :as classes]
            [babashka.nrepl.impl.sci :as nrepl-sci]
            [clojure.java.io :as io]
            [clojure.pprint :as pprint]
            [clojure.repl :as repl]
            [clojure.string :as str]
            [orchard.apropos :as apropos]
            [sci.core :as sci]
            [rewrite-clj.node :as node]
            [rewrite-clj.parser :as parser]))

(def max-output-chars 20000)

;;;; helpers

(defn truncate [s]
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

(defn with-captured-output*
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

;;;; what to use for common tasks
;;
;; Docstrings can't say "for HTML use Jsoup", so search checks these first.
;; Facts from the babashka agent skill, https://github.com/babashka/skills

(def task-hints
  [[#"(?i)html|scrap|jsoup|dom\b|css selector"
    "Parse HTML with Jsoup, built in: (import '[org.jsoup Jsoup]) (Jsoup/parse s). Not a pod and not regexes. Generate HTML with hiccup2.core."]
   [#"(?i)xml"
    "XML: clojure.data.xml, built in."]
   [#"(?i)json"
    "JSON: cheshire.core or clojure.data.json, built in."]
   [#"(?i)yaml|yml"
    "YAML: clj-yaml.core, built in. It parses YAML 1.1: yes/no/on/off become booleans, 010 is octal, 12:30 is 750. Quote such values to keep strings."]
   [#"(?i)csv"
    "CSV: clojure.data.csv, built in."]
   [#"(?i)transit"
    "Transit: cognitect.transit, built in."]
   [#"(?i)markdown"
    "Markdown to HTML: (str (hiccup2.core/html (nextjournal.markdown/->hiccup md))), built in."]
   [#"(?i)\bcli\b|command.?line|args|argv|option pars"
    "Command line arguments: babashka.cli, built in."]
   [#"(?i)file|director|path|glob|\bfs\b"
    "Files and directories: babashka.fs, built in."]
   [#"(?i)process|shell|subprocess|spawn|\bexec"
    "Processes and shell commands: babashka.process, built in."]
   [#"(?i)http|request|websocket|rest\b|\burl\b"
    "HTTP client: babashka.http-client (websockets: babashka.http-client.websocket). HTTP server: org.httpkit.server. All built in."]
   [#"(?i)template|selmer"
    "Templates: selmer.parser, built in."]
   [#"(?i)ffi|\bc lib|native lib|shared lib"
    "Calling C libraries: babashka.ffi, built in."]
   [#"(?i)terminal|tui|jline|readline"
    "Terminal: babashka.terminal and JLine 4 (org.jline.*), built in. For terminal UI apps add de.timokramer/charm.clj to bb.edn :deps."]
   [#"(?i)async|channel|go block"
    "Async: clojure.core.async, built in."]
   [#"(?i)build|uberjar|\bjar\b|deploy|publish"
    "Builds: clojure.tools.build.api and clojure.tools.deps are built in; run build.clj with bb. Publish with io.github.babashka/deps-deploy in bb.edn :deps."]
   [#"(?i)\blog"
    "Logging: taoensso.timbre or clojure.tools.logging, built in."]
   [#"(?i)rewrite|parse clojure|edamame"
    "Reading and rewriting Clojure code: rewrite-clj.zip, edamame.core, built in."]
   [#"(?i)\btest|spec\b|generative|property"
    "Tests: clojure.test, clojure.test.check; specs: clojure.spec.alpha. Built in."]
   [#"(?i)sqlite|postgres|duckdb|database|\bsql\b|jdbc"
    "Databases are not built in and JDBC drivers do not work. Add io.github.babashka/babashka.sqlite, babashka.postgres or babashka.duckdb (built on babashka.ffi) to bb.edn :deps; see https://github.com/babashka/skills."]
   [#"(?i)watch|filewatch|inotify"
    "File watching is not built in: add io.github.babashka/filewatcher to bb.edn :deps."]
   [#"(?i)exit|status code"
    "To exit with a code, throw (ex-info \"message\" {:babashka/exit 2}) rather than calling System/exit."]
   [#"(?i)nrepl|repl"
    "nREPL client: bb repl --connect [addr] -e '(code)' from the shell, or the built-in nrepl.core in a script. Do not write a bencode client."]])

(defn- hints-for [query]
  (seq (for [[re hint] task-hints :when (re-find re query)] hint)))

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
        out (->> [(section "Built in for this task" (hints-for query) identity)
                  (section "Namespaces" nss identity)
                  (section "Vars by name" by-name format-var-entry)
                  (section "Vars by docstring" by-doc format-var-entry)
                  (section "Classes" cls identity)]
                 (remove nil?))]
    (if (seq out)
      (str (str/join "\n\n" out)
           "\n\nUse doc for details on any of these.")
      (str "Nothing matches " (pr-str query) "."))))

;;;; eval environments
;;
;; Every evaluation runs in a fork of the context bb mcp started with
;; (sci/fork copies the namespace table, not the libraries). Forks share
;; the var objects they inherit, so a run that must not keep its changes
;; saves the roots of all inherited vars first and puts them back after.

(defonce config
  ;; set by babashka.mcp.server: :ctx is bb's SCI context, :about a thunk
  ;; that describes this bb
  (atom {}))

(defn tool-about [_]
  (if-let [about (:about @config)]
    (about)
    (str "babashka " (System/getProperty "babashka.version"))))

(defonce ^:private bare-ctx (delay (sci/init {})))

(defn- base-ctx
  "The context environments fork from. Code is only ever evaluated in
  forks, so this stays as it was when the server started, apart from
  namespaces the lookup tools load."
  []
  (or (:ctx @config) @bare-ctx))

(defonce ^:private envs (atom {}))

(defn- env!
  "The named environment, created from the base context on first use."
  [env-name]
  (-> (swap! envs (fn [m]
                    (if (contains? m env-name)
                      m
                      (assoc m env-name {:ctx (sci/fork (base-ctx)) :ns 'user}))))
      (get env-name)))

(defn- ctx-vars
  "The vars ctx can see, leaving out this server's own state."
  [ctx]
  (for [[ns-sym ns-map] (:namespaces @(:env ctx))
        :when (not (str/starts-with? (str ns-sym) "babashka.mcp."))
        [_ v] ns-map
        :when (var? v)]
    v))

(defn- save-state
  "What a discarded evaluation must put back. Built-in vars are read-only
  in a restricted fork, so for them only the method tables of
  multimethods (print-method...). For other vars, the root and, when the
  root is an atom, a volatile or a multimethod, its value or methods."
  [ctx]
  (into []
        (keep (fn [v]
                (try
                  (let [m (meta v)]
                    (when (and (not (:dynamic m)) (bound? v))
                      (let [root @v
                            multi? (instance? clojure.lang.MultiFn root)]
                        (cond
                          (:sci/built-in m) (when multi? [v root [:methods (methods root)]])
                          :else [v root (cond
                                          (instance? clojure.lang.Atom root) [:atom @root]
                                          (volatile? root) [:volatile @root]
                                          multi? [:methods (methods root)])]))))
                  (catch Exception _ nil))))
        (ctx-vars ctx)))

(defn- restore-state! [saved]
  (doseq [[v root [kind value]] saved]
    (try
      (when-not (identical? root @v)
        (alter-var-root v (constantly root)))
      (case kind
        :atom (when-not (identical? value @root) (reset! root value))
        :volatile (when-not (identical? value @root) (vreset! root value))
        :methods (when-not (= value (methods root))
                   (remove-all-methods root)
                   (doseq [[dispatch f] value]
                     (.addMethod ^clojure.lang.MultiFn root dispatch f)))
        nil)
      (catch Exception _ nil))))

(def ^:private unrestored-mutators
  "Functions and macros that change state shared with the environment.
  A discarded eval restores atoms, volatiles and multimethods held
  directly by a var, and var roots; these can reach further."
  '#{clojure.core/swap! clojure.core/reset! clojure.core/swap-vals! clojure.core/reset-vals!
     clojure.core/compare-and-set! clojure.core/vswap! clojure.core/vreset!
     clojure.core/alter-var-root clojure.core/intern clojure.core/alter-meta!
     clojure.core/reset-meta! clojure.core/ns-unmap clojure.core/ns-unalias clojure.core/remove-ns
     clojure.core/defmethod clojure.core/remove-method clojure.core/remove-all-methods
     clojure.core/prefer-method clojure.core/extend clojure.core/extend-type
     clojure.core/extend-protocol clojure.core/alter clojure.core/ref-set
     clojure.core/commute clojure.core/send clojure.core/send-off clojure.core/send-via
     clojure.core/add-watch clojure.core/remove-watch clojure.core/set-validator!
     clojure.core/aset clojure.core/deliver})

(defn- mutators-in
  "Sorted names of state-changing functions that code mentions, resolved
  in ns-sym of ctx, before and after macroexpansion. Best effort: it can't
  see into functions code calls, symbols resolved at run time or Java
  interop."
  [ctx ns-sym code]
  (try
    (let [{found :val}
          (sci/eval-string+
           ctx
           (str "(let [raw '[" code "\n]"
                "      all (concat (tree-seq coll? seq raw)"
                "                  (tree-seq coll? seq (clojure.walk/macroexpand-all raw)))]"
                "  (set (keep (fn [x] (when (symbol? x)"
                "                       (if (= 'set! x) 'set!"
                "                         (when-let [v (try (resolve x) (catch Exception _ nil))]"
                "                           (when (var? v) (symbol v))))))"
                "             all)))")
           {:ns (sci/find-ns ctx ns-sym)})]
      (seq (sort (filter #(or (= 'set! %) (unrestored-mutators %)) found))))
    (catch Exception _ nil)))

(def ^:private exit-classes #{"System" "java.lang.System" "Runtime" "java.lang.Runtime"})

(defn- exits-process?
  "True when code mentions a call that ends the process, and with it the
  server: System/exit, Runtime .exit or .halt, babashka.process/exec."
  [code]
  (let [forms (try (read-string (str "[" code "\n]")) (catch Exception _ nil))]
    (boolean
     (some (fn [x]
             (and (symbol? x)
                  (or (and (exit-classes (namespace x)) (#{"exit" "halt"} (name x)))
                      ('#{.exit .halt} x)
                      (and (= "exec" (name x))
                           (some-> (namespace x) (str/ends-with? "process"))))))
           (tree-seq coll? seq forms)))))

;; one evaluation at a time: environments share the vars they inherit
(defonce ^:private eval-permit (java.util.concurrent.Semaphore. 1))

;; When the running evaluation must stop. It lives here, not in a closure
;; over each eval's deadline, because functions an evaluation defines keep
;; the context they were defined in, :interrupt-fn included: a function
;; from an earlier eval_persist must answer to the current deadline.
(defonce ^:private eval-deadline (atom Long/MAX_VALUE))

(defn- check-deadline []
  (when (> (System/currentTimeMillis) @eval-deadline)
    (throw (ex-info "Evaluation timed out" {::timeout true}))))

(defn- format-value [v]
  (binding [*print-length* 100 *print-level* 10]
    (let [s (pr-str v)]
      (if (< (count s) 100) s (with-out-str (pprint/pprint v))))))

(defn- run-eval
  "Evaluates code in ctx starting in namespace ns-sym, stopping it after
  timeout ms. With keep? false, evaluates with built-in vars read-only,
  restores the state of inherited vars afterwards (see save-state) and
  notes state-changing calls it can't vouch for. Returns the tool result."
  [{:keys [ctx ns-sym code timeout keep? label on-ns]}]
  (cond
    (exits-process? code)
    {:error? true
     :text (str "Refused: this code would end the process, and with it the MCP server"
                " (System/exit, Runtime .exit/.halt or babashka.process/exec)."
                " To signal failure, throw (ex-info \"message\" {:babashka/exit 1}) instead.")}

    (not (.tryAcquire ^java.util.concurrent.Semaphore eval-permit
                      (long timeout) java.util.concurrent.TimeUnit/MILLISECONDS))
    {:error? true
     :text (str "Another evaluation is still running after " timeout " ms. Try again later.")}

    :else
    (let [_ (reset! eval-deadline (+ (System/currentTimeMillis) timeout))
          ;; SCI calls this on every fn and loop entry, so even a busy loop stops
          ctx (cond-> (assoc ctx :interrupt-fn check-deadline)
                ;; built-in vars are read-only when restricted
                (not keep?) (assoc :unrestricted false))
          res (with-timeout (+ timeout 1000)
                #(let [saved (when-not keep? (save-state ctx))
                       mutators (when-not keep? (mutators-in ctx ns-sym code))]
                   (try
                     (assoc
                      (with-captured-output*
                       (fn []
                         (let [start (or (sci/find-ns ctx ns-sym)
                                         (do (sci/eval-string* ctx (str "(require '" ns-sym ")"))
                                             (sci/find-ns ctx ns-sym)))
                               ;; without this, vars defined here would claim this file as theirs
                               {:keys [val ns]} (binding [*file* "NO_SOURCE_PATH"]
                                                  (sci/eval-string+ ctx code {:ns start}))]
                           (when on-ns (on-ns (ns-name ns)))
                           {:value (format-value val) :ns (ns-name ns)})))
                      :mutators mutators)
                     (finally
                       (reset! eval-deadline Long/MAX_VALUE)
                       (when saved (restore-state! saved))
                       (.release ^java.util.concurrent.Semaphore eval-permit)))))]
      (if (or (= ::timeout res)
              (some #(::timeout (ex-data %)) (take-while some? (iterate ex-cause (:error res)))))
        {:error? true
         :text (str "Timed out after " timeout " ms. The evaluation was stopped."
                    " A blocking Java call that ignores interrupts may keep running"
                    " in the background and hold up the next evaluation.")}
        (let [{:keys [value out err error mutators]} res]
          {:error? (boolean error)
           :text (truncate
                  (str (when (seq out) (str "--- stdout ---\n" out "\n"))
                       (when (seq err) (str "--- stderr ---\n" err "\n"))
                       (if error
                         (str "--- exception ---\n"
                              (.getName (class error)) ": " (ex-message error)
                              (when-let [d (not-empty (ex-data error))]
                                (str "\n" (pr-str (dissoc d :sci.impl/callstack)))))
                         (str "--- value ---\n" (str/trimr (:value value))))
                       "\n--- " label (when-let [n (:ns value)] (str ", ns " n)) " ---"
                       (when mutators
                         (str "\nNote: this code uses " (str/join ", " mutators) "."
                              " Discarding restores var roots and the atoms, volatiles and"
                              " multimethods vars hold directly, and built-in vars are"
                              " read-only here, but other state it reaches (nested atoms,"
                              " refs, agents, protocol extensions, Java objects, files) may"
                              " have changed for good."))))})))))

(defn- eval-in-env [{:keys [code env ns timeout_ms]} keep?]
  (let [env-name (or env "default")
        {:keys [ctx] :as e} (env! env-name)]
    (run-eval {:ctx (if keep? ctx (sci/fork ctx))
               :ns-sym (symbol (or ns (:ns e)))
               :code code
               :timeout (or timeout_ms 30000)
               :keep? keep?
               :label (str "env " env-name (when-not keep? ", changes discarded"))
               :on-ns (when (and keep? (nil? ns))
                        #(swap! envs assoc-in [env-name :ns] %))})))

(defn tool-eval [args] (eval-in-env args false))

(defn tool-eval-persist [args] (eval-in-env args true))

(defn tool-isolated-eval [{:keys [code ns timeout_ms]}]
  (run-eval {:ctx (sci/fork (base-ctx))
             :ns-sym (symbol (or ns "user"))
             :code code
             :timeout (or timeout_ms 30000)
             :keep? false
             :label "fresh environment, discarded"}))

(defn tool-list-envs [_]
  (let [es @envs]
    (if (seq es)
      (str/join "\n" (for [[n {:keys [ns]}] (sort-by key es)]
                       (str n " (ns " ns ")")))
      "No environments yet. eval and eval_persist create \"default\" on first use.")))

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
    :description "Try Clojure code with babashka: returns the value (pretty printed) plus captured stdout and stderr, then throws away the changes to the environment. Defs, requires, aliases, namespace switches, var roots, and the atoms, volatiles and multimethods held directly by vars are put back; built-in vars are read-only. Other state the code reaches (nested atoms, refs, agents, protocol extensions, Java objects, files, processes) can still change; the result notes state-changing calls it spots. Use eval_persist to keep changes. Code runs with the same permissions as this server; do not call System/exit, throw (ex-info msg {:babashka/exit n}) instead."
    :inputSchema {:type "object"
                  :properties {:code {:type "string" :description "One or more Clojure forms; the value of the last is returned"}
                               :env {:type "string" :description "Environment to start from (default \"default\"); see eval_persist"}
                               :ns {:type "string" :description "Namespace to evaluate in (default: the environment's current namespace, initially user)"}
                               :timeout_ms {:type "integer" :description "Default 30000"}}
                  :required ["code"]}
    :fn tool-eval}
   {:name "eval_persist"
    :description "Evaluate Clojure code with babashka and keep its changes in a named environment, REPL style: defs, requires, aliases and the current namespace (after in-ns or ns) are there for the next eval or eval_persist with the same env. Environments are isolated from each other and are created on first use from babashka's state when the server started. The lookup tools (doc, apropos, source...) do not see environment definitions; evaluate (clojure.repl/doc my-fn) instead. Returns the value plus captured stdout and stderr."
    :inputSchema {:type "object"
                  :properties {:code {:type "string" :description "One or more Clojure forms; the value of the last is returned"}
                               :env {:type "string" :description "Environment name (default \"default\")"}
                               :ns {:type "string" :description "Namespace to evaluate in (default: the environment's current namespace, initially user)"}
                               :timeout_ms {:type "integer" :description "Default 30000"}}
                  :required ["code"]}
    :fn tool-eval-persist}
   {:name "isolated_eval"
    :description "Evaluate Clojure code in a fresh environment, as babashka was when the server started, and throw the environment away afterwards. Nothing from earlier eval_persist calls is visible. Returns the value plus captured stdout and stderr."
    :inputSchema {:type "object"
                  :properties {:code {:type "string" :description "One or more Clojure forms; the value of the last is returned"}
                               :ns {:type "string" :description "Namespace to evaluate in (default user)"}
                               :timeout_ms {:type "integer" :description "Default 30000"}}
                  :required ["code"]}
    :fn tool-isolated-eval}
   {:name "list_envs"
    :description "Eval environments that exist, with the current namespace of each."
    :inputSchema {:type "object" :properties {}}
    :fn tool-list-envs}
   {:name "about"
    :description "This babashka's version, build features and the versions of its built-in libraries (like bb describe and bb print-deps). Check it before claiming bb lacks a feature."
    :inputSchema {:type "object" :properties {}}
    :fn tool-about}])

(def tools-by-name (into {} (map (juxt :name identity)) tools))
