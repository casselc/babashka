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
  [{:keys [ctx ns-sym code timeout keep? label on-ns file]}]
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
                               {:keys [val ns]} (binding [*file* (or file "NO_SOURCE_PATH")]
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
         :ran? true
         :text (str "Timed out after " timeout " ms. The evaluation was stopped."
                    " A blocking Java call that ignores interrupts may keep running"
                    " in the background and hold up the next evaluation.")}
        (let [{:keys [value out err error mutators]} res]
          {:error? (boolean error)
           :ran? true
           :ns (:ns value)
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

(defn- log-eval!
  "Appends a persistent evaluation to env-name's fiddle log: the code, the
  namespace it started in and the one it ended in (nil when it failed)."
  [env-name entry]
  (swap! envs update-in [env-name :log] (fnil conj []) entry))

(defn- eval-in-env [{:keys [code env ns timeout_ms]} keep? & [{:keys [file]}]]
  (let [env-name (or env "default")
        {:keys [ctx] :as e} (env! env-name)
        start-ns (symbol (or ns (:ns e)))
        res (run-eval {:ctx (if keep? ctx (sci/fork ctx))
                       :ns-sym start-ns
                       :code code
                       :file file
                       :timeout (or timeout_ms 30000)
                       :keep? keep?
                       :label (str "env " env-name (when-not keep? ", changes discarded"))
                       :on-ns (when (and keep? (nil? ns))
                                #(swap! envs assoc-in [env-name :ns] %))})]
    (when (and keep? (:ran? res))
      (log-eval! env-name {:code code :ns start-ns
                           :end-ns (when-not (:error? res) (:ns res))
                           :file file}))
    res))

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
      (str/join "\n" (for [[n {:keys [ns log]}] (sort-by key es)]
                       (str n " (ns " ns ", " (count (filter :end-ns log))
                            " logged evals)")))
      "No environments yet. eval and eval_persist create \"default\" on first use.")))

;;;; fiddle log: what eval_persist did, replayable as a script

(defn- log-of [env-name]
  (or (get-in @envs [env-name :log])
      (throw (ex-info (str "No evals logged in environment " (pr-str env-name) "."
                           " eval_persist logs its code; eval and isolated_eval do not.")
                      {}))))

(defn tool-env-history [{:keys [env]}]
  (let [env-name (or env "default")
        log (log-of env-name)]
    (str "Fiddle log of environment " env-name ", oldest first. eject writes the"
         " successful entries as a script; failed ones are left out, though forms"
         " before the failure did take effect.\n\n"
         (str/join "\n\n"
                   (map-indexed
                    (fn [i {:keys [code ns end-ns file]}]
                      (str "[" (inc i) "] ns " ns
                           (when (and end-ns (not= ns end-ns)) (str " -> " end-ns))
                           (when-not end-ns " FAILED")
                           (when file (str " (loaded from " file ")"))
                           "\n" (str/trim code)))
                    log)))))

(def ^:private eject-marker ";; Ejected from a bb mcp environment")

(defn- strip-script-header
  "code without a shebang line and the header eject writes, so loading an
  ejected script and ejecting it again does not stack headers."
  [code]
  (let [lines (str/split-lines code)
        lines (if (some-> (first lines) (str/starts-with? "#!")) (rest lines) lines)
        lines (if (some-> (first lines) (str/starts-with? eject-marker))
                (rest (drop-while #(str/starts-with? % ";;") lines))
                lines)]
    (str/join "\n" lines)))

(defn- form-parts
  "The non-whitespace children of a list node, or nil for other nodes."
  [n]
  (when (= :list (node/tag n))
    (seq (remove #(or (node/whitespace-or-comment? %) (= :uneval (node/tag %)))
                 (node/children n)))))

(defn- sym-of
  "The symbol a node names, looking through metadata and a quote."
  [n]
  (when n
    (case (node/tag n)
      :token (let [v (try (node/sexpr n) (catch Exception _ nil))] (when (symbol? v) v))
      :meta (sym-of (last (remove node/whitespace-or-comment? (node/children n))))
      :quote (sym-of (first (remove node/whitespace-or-comment? (node/children n))))
      nil)))

(defn- def-key
  "What a top-level form defines, as a key that a later definition of the
  same thing shares, or nil. Also returns the namespace after the form."
  [n ns-sym]
  (let [[head nm dispatch] (form-parts n)
        head (sym-of head)
        hn (some-> head name)
        target (sym-of nm)]
    (cond
      (and (#{"ns" "in-ns"} hn) (nil? (namespace head)) target)
      [nil target]

      (nil? hn) [nil ns-sym]

      (= "defmethod" hn)
      [(when target [:method ns-sym target (some-> dispatch node/string)]) ns-sym]

      ;; clojure.spec's s/def and friends define a keyword, not a var
      (and (namespace head) (= "def" hn) nm)
      [[:other head (node/string nm)] ns-sym]

      (and (str/starts-with? hn "def") target)
      [[:var ns-sym (symbol (name target))] ns-sym]

      :else [nil ns-sym])))

(def ^:private loading-heads
  '#{"ns" "require" "use" "import" "add-deps" "load-file" "refer"})

(defn- form-symbols [n]
  (set (keep #(when (= :token (node/tag %))
                (let [v (try (node/sexpr %) (catch Exception _ nil))]
                  (when (symbol? v) (symbol (name v)))))
             (tree-seq node/inner? node/children n))))

(defn- log-forms
  "The top-level nodes of entries' code, whitespace and comments included,
  in order: {:entry i :node :key :ns :end-ns}, :key from def-key, :ns the
  namespace the form runs in and :end-ns the one after it."
  [entries]
  (vec (for [[i {:keys [code ns]}] (map-indexed vector entries)
             f (loop [[n & more] (node/children (parser/parse-string-all (strip-script-header code)))
                      ns-sym ns acc []]
                 (if-not n
                   acc
                   (let [[k ns'] (if (node/whitespace-or-comment? n)
                                   [nil ns-sym]
                                   (def-key n ns-sym))]
                     (recur more ns' (conj acc {:node n :key k :ns ns-sym :end-ns ns'})))))]
         (assoc f :entry i))))

(defn- form-symbols*
  "Every symbol in a node, as written."
  [n]
  (set (keep #(when (= :token (node/tag %))
                (let [v (try (node/sexpr %) (catch Exception _ nil))]
                  (when (symbol? v) v)))
             (tree-seq node/inner? node/children n))))

(defn- keep-last-defs
  "entries ({:code :ns}) with only one definition of each var left: the
  last one, put where the first one was, as when a definition is edited
  in place in a file. It stays where it was last evaluated when it uses
  a var first defined after that spot, or a require came in between.
  Returns [entries dropped-count]."
  [entries]
  (let [forms (log-forms entries)
        positions (group-by :key (keep-indexed (fn [p f] (when (:key f) (assoc f :pos p))) forms))
        first-pos (into {} (for [[k ps] positions] [k (:pos (first ps))]))
        slot (into {}
                   (for [[k ps] positions
                         :when (next ps)
                         :let [from (:pos (first ps))
                               final (last ps)
                               between (subvec forms (inc from) (:pos final))
                               used (form-symbols (:node final))
                               later-var? (some (fn [{fk :key}]
                                                  (and (= :var (first fk))
                                                       (> (first-pos fk) from)
                                                       (used (nth fk 2))))
                                                between)
                               loads? (some (fn [{n :node}]
                                              (some-> (first (form-parts n)) sym-of name loading-heads))
                                            between)]]
                     [k (if (or later-var? loads?) (:pos final) from)]))
        out (map-indexed
             (fn [p {:keys [key node] :as f}]
               (assoc f :text
                      (cond
                        (not (slot key)) (node/string node)
                        (= p (slot key)) (node/string (:node (last (positions key))))
                        :else nil)))
             forms)
        dropped (count (filter #(and (:key %) (nil? (:text %))) out))
        texts (reduce (fn [m {:keys [entry text]}] (update m entry str text)) {} out)]
    [(->> entries
          (map-indexed (fn [i e] (assoc e :code (get texts i ""))))
          (remove #(str/blank? (:code %))))
     dropped]))

(defn- starts-with-ns?
  "True when code's first form is an ns form, which needs no in-ns before it."
  [code]
  (let [n (->> (node/children (parser/parse-string-all (strip-script-header code)))
               (remove node/whitespace-or-comment?)
               first)]
    (= "ns" (some-> n form-parts first sym-of str))))

(defn- script-text [env-name entries summary]
  (let [lines (transient [(str "#!/usr/bin/env bb")
                          (str eject-marker " (" (pr-str env-name) ") on "
                               (java.time.LocalDate/now) ".")
                          (str ";; " summary)
                          ";; Run it with: bb <this file>"
                          ""])]
    (loop [[{:keys [code ns end-ns]} & more] entries
           current 'user
           seen #{'user}
           lines lines]
      (if-not code
        (str (str/trim (str/replace (str/join "\n" (persistent! lines)) #"\n{3,}" "\n\n")) "\n")
        (let [switch (when (and (not= ns current) (not (starts-with-ns? code)))
                       (str (when-not (seen ns)
                              (str "(when-not (find-ns '" ns ") (require '" ns "))\n"))
                            "(in-ns '" ns ")\n"))]
          (recur more
                 (or end-ns ns)
                 (conj seen ns end-ns)
                 (conj! lines (str switch (str/trim (strip-script-header code)) "\n"))))))))

(defn- resolve-in-env
  "For each symbol in syms, the qualified symbol of the var it resolves to
  in namespace ns-sym of ctx, or nil."
  [ctx ns-sym syms]
  (if-let [the-ns (sci/find-ns ctx ns-sym)]
    (try
      (:val (sci/eval-string+
             ctx
             (str "(mapv (fn [s] (let [v (try (resolve s) (catch Exception _ nil))]"
                  " (when (var? v) (symbol v)))) '" (pr-str (vec syms)) ")")
             {:ns the-ns}))
      (catch Exception _ (repeat (count syms) nil)))
    (repeat (count syms) nil)))

(defn- defined-names
  "Var names a def form makes: its name, plus a record's constructors and
  a protocol's methods."
  [n]
  (let [[head nm & more] (form-parts n)
        hn (some-> (sym-of head) name)
        target (sym-of nm)]
    (when target
      (let [base (symbol (name target))]
        (case hn
          ("defrecord" "deftype")
          (cond-> [base (symbol (str "->" base))]
            (= "defrecord" hn) (conj (symbol (str "map->" base))))
          "defprotocol"
          (into [base] (keep #(some-> (first (form-parts %)) sym-of name symbol)) more)
          [base])))))

(def ^:private extending-heads
  '#{"defmethod" "extend-protocol" "extend-type" "extend" "prefer-method"})

(defn- log-definer
  "Qualified var symbol -> the form (from log-forms) holding its last
  definition."
  [forms]
  (reduce (fn [m f]
            (if (= :var (first (:key f)))
              (reduce #(assoc %1 (symbol (str (:ns f)) (str %2)) f) m
                      (defined-names (:node f)))
              m))
          {} forms))

(defn- select-forms
  "The forms needed to define the vars named in var-names, with their final
  drafts and transitive dependencies on vars defined in the log, and the
  ns, require and import forms of their namespaces. Also defmethods and
  protocol extensions of included vars. Returns [entries missing]."
  [ctx current-ns entries var-names]
  (let [forms (log-forms entries)
        code-forms (vec (keep-indexed (fn [p f] (when-not (node/whitespace-or-comment? (:node f))
                                                   (assoc f :pos p)))
                                      forms))
        definer (log-definer code-forms)
        deps-of (memoize
                 (fn [f]
                   (let [syms (vec (form-symbols* (:node f)))]
                     (->> (resolve-in-env ctx (:ns f) syms)
                          (keep definer)
                          (remove #(= (:pos %) (:pos f)))
                          distinct))))
        wanted (for [v var-names
                     :let [sym (symbol v)
                           q (or (first (resolve-in-env ctx current-ns [sym]))
                                 (when (namespace sym) sym))]]
                 [v (definer q)])
        missing (seq (for [[v f] wanted :when (nil? f)] v))
        ;; depth-first, dependencies first. A dependency still being
        ;; visited is a cycle (mutual recursion): declare it instead.
        order (atom []) visiting (atom #{}) done (atom #{})
        visit (fn visit [f]
                (when-not (@visiting (:pos f))
                  (swap! visiting conj (:pos f))
                  (doseq [d (deps-of f)]
                    (if (and (@visiting (:pos d)) (not (@done (:pos d))))
                      (when (= (:ns d) (:ns f))
                        (swap! order conj
                               {:declare (str "(declare " (str/join " " (defined-names (:node d))) ")")
                                :ns (:ns f) :end-ns (:ns f) :pos (- -1 (count @order))}))
                      (visit d)))
                  (swap! done conj (:pos f))
                  (swap! order conj f)))
        _ (run! visit (keep second wanted))
        order @order
        included (set (map :pos order))
        included-vars (set (for [[q f] definer :when (included (:pos f))] q))
        ;; a defmethod or extension belongs to its multimethod or protocol:
        ;; the second element, or for extend-type any protocol named at top level
        extensions (filter (fn [f]
                             (let [[head target & more] (form-parts (:node f))
                                   hn (some-> (sym-of head) name)
                                   targets (keep sym-of (if (= "extend-type" hn) more [target]))]
                               (and (extending-heads hn)
                                    (some included-vars (resolve-in-env ctx (:ns f) targets)))))
                           code-forms)
        ;; the last defmethod per dispatch value only
        extensions (sort-by :pos (vals (reduce (fn [m f] (assoc m (or (:key f) (:pos f)) f)) {} extensions)))
        head-of #(some-> (first (form-parts (:node %))) sym-of name)
        setup (filter #(loading-heads (head-of %)) code-forms)
        setup-by-ns (group-by #(if (= "ns" (head-of %)) (:end-ns %) (:ns %)) setup)
        log-nss (set (keys setup-by-ns))
        out (atom []) set-up (atom #{})
        ensure-ns! (fn ensure-ns! [n]
                     (when-not (@set-up n)
                       (swap! set-up conj n)
                       ;; namespaces the log defines must exist before a require of them
                       (doseq [f (get setup-by-ns n)
                               dep (form-symbols* (:node f))
                               :when (and (not= dep n) (log-nss dep))]
                         (ensure-ns! dep))
                       (swap! out into (get setup-by-ns n))))
        _ (doseq [f (concat order extensions)]
            (ensure-ns! (:ns f))
            (swap! out conj f))
        out @out]
    [(for [f (distinct out)]
       {:code (or (:declare f) (node/string (:node f))) :ns (:ns f) :end-ns (:end-ns f)})
     missing]))

(defn- env-source
  "The latest logged definition of symbol in environment env-name, as text,
  or nil."
  [env-name symbol]
  (when-let [{:keys [ctx ns log]} (get @envs env-name)]
    (let [entries (filter :end-ns log)
          sym (clojure.core/symbol symbol)
          q (or (first (resolve-in-env ctx ns [sym])) (when (namespace sym) sym))
          f (get (log-definer (log-forms entries)) q)]
      (when f
        (str ";; latest definition of " q " in env " env-name
             ", from eval_persist call " (inc (:entry f)) " of env_history\n"
             (node/string (:node f)))))))

(defn tool-source-in-env
  "source, looking in an environment's fiddle log first when env is given,
  and in the default environment's when the var is not built in."
  [{:keys [symbol env] :as args}]
  (or (when env
        (or (env-source env symbol)
            (throw (ex-info (str "No logged definition of " symbol " in env " env "."
                                 " Only eval_persist calls are logged.") {}))))
      (let [res (tool-source args)]
        (if (and (string? res)
                 (re-find #"^(Could not resolve|.* was defined with eval)" res))
          (or (env-source "default" symbol) res)
          res))))

(defn tool-eject [{:keys [env path last_def_only overwrite vars main]}]
  (let [env-name (or env "default")
        vars (cond-> (vec vars) (and main (not (some #{main} vars))) (conj main))
        entries (filter :end-ns (log-of env-name))
        _ (when (empty? entries)
            (throw (ex-info (str "Environment " env-name " has no successful eval_persist calls to eject.") {})))
        [entries summary]
        (cond
          (seq vars)
          (let [{:keys [ctx ns]} (env! env-name)
                [forms missing] (select-forms ctx ns entries vars)]
            (when missing
              (throw (ex-info (str "No definition in the log of environment " env-name
                                   " for: " (str/join ", " missing) ".") {})))
            (let [main-sym (when main
                             (or (first (resolve-in-env ctx ns [(symbol main)]))
                                 (symbol main)))
                  ;; runs when bb runs the file, not when env_load or load-file loads it
                  entry (when main-sym
                          {:code (str "(when (= *file* (System/getProperty \"babashka.file\"))\n"
                                      "  (apply " (name main-sym) " *command-line-args*))")
                           :ns (symbol (namespace main-sym))
                           :end-ns (symbol (namespace main-sym))})]
              [(cond-> (vec forms) entry (conj entry))
               (str "The final definitions of " (str/join ", " vars)
                    " and what they depend on (" (count forms) " forms)."
                    (when main-sym (str " Running the file calls " main-sym
                                        " with the command line arguments.")))]))

          last_def_only
          (let [[es dropped] (keep-last-defs entries)]
            [es (str (count es) " evaluations, replayed in order."
                     (when (pos? dropped)
                       (str " " dropped " earlier definitions superseded later were left out.")))])

          :else [entries (str (count entries) " evaluations, replayed in order.")])
        text (script-text env-name entries summary)]
    (if-not path
      (str text "\n;; --- preview only, nothing written. Pass path to write it; a relative"
           " path resolves against " (System/getProperty "user.dir") " ---")
      (let [f (io/file path)]
        (if (and (.exists f) (not overwrite))
          {:error? true
           :text (str (.getAbsolutePath f) " exists. Pass overwrite=true to replace it.")}
          (do (some-> (.getAbsoluteFile f) .getParentFile .mkdirs)
              (spit f text)
              (str "Wrote " (count (str/split-lines text)) " lines to " (.getAbsolutePath f)
                   " (working directory " (System/getProperty "user.dir") "). " summary
                   " Run it with: bb " (.getPath f)
                   "\nThe environment is unchanged. Remember that eval discards REPL state but"
                   " not side effects such as files it wrote.")))))))

(defn tool-env-load [{:keys [env path replace timeout_ms]}]
  (let [env-name (or env "default")
        f (io/file path)]
    (cond
      (not (.isFile f))
      {:error? true :text (str "No file " (.getAbsolutePath f) ".")}

      (and (contains? @envs env-name) (not replace))
      {:error? true
       :text (str "Environment " env-name " already exists. Pass replace=true to start it"
                  " over from the file, or name a new env.")}

      :else
      (do (swap! envs dissoc env-name)
          (eval-in-env {:code (strip-script-header (slurp f))
                        :env env-name
                        :timeout_ms (or timeout_ms 120000)}
                       true
                       {:file (.getAbsolutePath f)})))))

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
    :description "Source code of a var (clojure.repl/source-fn). With env, the latest definition of a var you made with eval_persist in that environment (its current draft); without env, vars that bb does not have are looked up in the default environment. Works offline for code loaded from files and for bundled sources. For built-in vars bb downloads the matching library jars from Maven, which needs network access; otherwise the definition's file and line are returned."
    :inputSchema {:type "object"
                  :properties {:symbol {:type "string" :description "e.g. babashka.fs/glob, or my-fn with env"}
                               :env {:type "string" :description "Environment whose eval_persist log to read the definition from"}
                               :timeout_ms {:type "integer" :description "Default 60000"}}
                  :required ["symbol"]}
    :fn tool-source-in-env}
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
    :description "Evaluate Clojure code with babashka and keep its changes in a named environment, REPL style: defs, requires, aliases and the current namespace (after in-ns or ns) are there for the next eval or eval_persist with the same env. Environments are isolated from each other and are created on first use from babashka's state when the server started. The lookup tools other than source (doc, apropos...) do not see environment definitions; evaluate (clojure.repl/doc my-fn) instead. Returns the value plus captured stdout and stderr. Workflow for a script, all in one env: eval_persist (defn fetch ...) and (defn main ...); to change one, read its current draft with source {symbol: \"fetch\", env}, then eval_persist the new defn; check it with eval {code: \"(fetch 3)\"} so checks stay out of the export; preview with eject {vars: [\"fetch\"]}; write with eject {main: \"main\", path: \"report.clj\"}; run it with bb report.clj. After editing the file on disk, env_load {path, env, replace: true} makes it the environment again."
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
   {:name "env_history"
    :description "The fiddle log of an environment: each eval_persist call's code, in order, with the namespace it ran in and whether it failed. Use it to review how you got to the current state before eject."
    :inputSchema {:type "object"
                  :properties {:env {:type "string" :description "Environment name (default \"default\")"}}}
    :fn tool-env-history}
   {:name "eject"
    :description "Turn an environment's successful eval_persist calls into a runnable babashka script a human can keep: the code in order, with in-ns forms where the namespace changed, so requires and add-deps run before the code that needs them. Without path, returns the script text; with path, writes it there. eval and isolated_eval calls are not part of it. Review the result: exploratory calls with side effects are kept as they were. To export just the code a program needs, pass main (its entry function) and/or vars: preview without path, then write with path."
    :inputSchema {:type "object"
                  :properties {:env {:type "string" :description "Environment name (default \"default\")"}
                               :path {:type "string" :description "File to write, e.g. scripts/report.clj. Relative to the server's working directory."}
                               :last_def_only {:type "boolean" :description "Keep only the last definition of each var (and defmethod, s/def), dropping earlier drafts. The last draft goes where the first one was, as if edited in place in a file, unless it needs a var or require that came later; then it stays where it was evaluated. Best effort: review the script."}
                               :overwrite {:type "boolean" :description "Replace path if it exists (default false)"}
                               :main {:type "string" :description "Entry function, e.g. \"main\" or \"app.cli/-main\". Exports it and what it needs, like vars, and ends the script with (apply main *command-line-args*), run only when bb runs the file, so env_load can still load it."}
                               :vars {:type "array" :items {:type "string"}
                                      :description "Export only these vars (e.g. [\"report\" \"app.core/render\"]): the final definition of each, the vars they use that the log defines, their namespaces' ns and require forms, and defmethods and protocol extensions for them, dependencies first. Probes and one-off calls are left out."}}}
    :fn tool-eject}
   {:name "env_load"
    :description "Start an environment from a Clojure or bb file, for example a script eject wrote and a human then edited. The file is evaluated as one eval_persist call, so its definitions, requires and final namespace are there for the next eval_persist and it shows in env_history."
    :inputSchema {:type "object"
                  :properties {:path {:type "string" :description "File to load, relative to the server's working directory"}
                               :env {:type "string" :description "Environment name (default \"default\")"}
                               :replace {:type "boolean" :description "Discard an existing environment of that name first (default false)"}
                               :timeout_ms {:type "integer" :description "Default 120000"}}
                  :required ["path"]}
    :fn tool-env-load}
   {:name "about"
    :description "This babashka's version, build features and the versions of its built-in libraries (like bb describe and bb print-deps). Check it before claiming bb lacks a feature."
    :inputSchema {:type "object" :properties {}}
    :fn tool-about}])

(def tools-by-name (into {} (map (juxt :name identity)) tools))
