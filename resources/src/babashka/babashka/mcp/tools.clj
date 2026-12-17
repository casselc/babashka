(ns babashka.mcp.tools
  "The tools `bb mcp` offers. Each entry of `tools` holds :name, :description, :inputSchema and :fn, a
  function of the arguments map (keyword keys) that returns a string, or a
  map of :text and :error?. babashka.mcp.server knows nothing else about
  them, so tools can be added or swapped here without touching the
  protocol code."
  (:require [babashka.classes :as classes]
            [babashka.mcp.progress :as progress]
            [babashka.mcp.repair :as repair]
            [babashka.nrepl.impl.sci :as nrepl-sci]
            [clojure.java.io :as io]
            [edamame.core :as edamame]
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
  *out* and *err* is captured, into out and err when given, so it can
  never reach the protocol stream."
  ([f] (with-captured-output* f (java.io.StringWriter.) (java.io.StringWriter.)))
  ([f out err]
  (let [res (binding [*out* out *err* err]
              (try {:value (f)}
                   (catch Throwable e {:error e})))]
    (assoc res :out (str out) :err (str err)))))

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
                            (when-let [d (first-line (:doc m))]
                 ;; markdown links cost context and say little here
                 (str "\n    " (-> d
                                  (str/replace #"\[([^\]]+)\]\([^)]*\)" "$1")
                                  (str/replace #"\[\[([^\]]+)\]\]" "$1")))))))))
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

;;;; categories: what to use for common tasks
;;
;; Docstrings can't say "for HTML use Jsoup", so search checks these first.
;; An empty search lists the categories; a category's name shows its key
;; vars, documented from the binary. Facts from the babashka agent skill,
;; https://github.com/babashka/skills

(def categories
  "[name summary match hint key-vars-and-classes]"
  [["json" "JSON" #"(?i)json"
    "cheshire.core or clojure.data.json."
    '[cheshire.core/parse-string cheshire.core/generate-string cheshire.core/parse-stream
      clojure.data.json/read-str clojure.data.json/write-str]]
   ["edn" "EDN and printing data" #"(?i)\bedn\b|pretty.?print|pprint"
    "clojure.edn reads EDN safely; pr-str and clojure.pprint write it."
    '[clojure.edn/read-string clojure.edn/read clojure.core/pr-str clojure.pprint/pprint]]
   ["yaml" "YAML" #"(?i)yaml|yml"
    "clj-yaml.core parses YAML 1.1: yes/no/on/off become booleans, 010 is octal, 12:30 is 750. Quote such values to keep strings."
    '[clj-yaml.core/parse-string clj-yaml.core/generate-string]]
   ["csv" "CSV" #"(?i)csv"
    "clojure.data.csv."
    '[clojure.data.csv/read-csv clojure.data.csv/write-csv]]
   ["xml" "XML" #"(?i)xml"
    "clojure.data.xml."
    '[clojure.data.xml/parse-str clojure.data.xml/emit-str clojure.data.xml/sexp-as-element]]
   ["transit" "Transit" #"(?i)transit"
    "cognitect.transit."
    '[cognitect.transit/reader cognitect.transit/read cognitect.transit/writer cognitect.transit/write]]
   ["html" "HTML parsing and generation" #"(?i)html|scrap|jsoup|dom\b|css selector"
    "Parse HTML with Jsoup: (import '[org.jsoup Jsoup]) (Jsoup/parse s). Not a pod and not regexes. Generate HTML with hiccup2.core."
    '[org.jsoup.Jsoup hiccup2.core/html]]
   ["markdown" "Markdown" #"(?i)markdown"
    "To HTML: (str (hiccup2.core/html (nextjournal.markdown/->hiccup md)))."
    '[nextjournal.markdown/parse nextjournal.markdown/->hiccup]]
   ["templates" "Text templates" #"(?i)template|selmer"
    "selmer.parser."
    '[selmer.parser/render selmer.parser/render-file]]
   ["strings" "Strings and regexes" #"(?i)string|regex|\bsplit|replace"
    "clojure.string and the regex functions in clojure.core."
    '[clojure.string/split clojure.string/join clojure.string/replace clojure.string/includes?
      clojure.string/split-lines clojure.core/re-find clojure.core/re-seq]]
   ["files" "Files, directories and paths" #"(?i)file|director|path|glob|\bfs\b"
    "babashka.fs; clojure.java.io for readers and writers."
    '[babashka.fs/glob babashka.fs/list-dir babashka.fs/exists? babashka.fs/read-all-lines
      babashka.fs/create-dirs babashka.fs/delete-tree babashka.fs/copy babashka.fs/with-temp-dir
      clojure.java.io/reader]]
   ["processes" "Shell commands and processes" #"(?i)process|shell|subprocess|spawn|\bexec"
    "babashka.process. shell throws on a non-zero exit; process does not."
    '[babashka.process/shell babashka.process/process babashka.process/destroy-tree babashka.fs/which]]
   ["http" "HTTP client and server" #"(?i)http|request|websocket|rest\b|\burl\b"
    "Client babashka.http-client (websockets: babashka.http-client.websocket), server org.httpkit.server."
    '[babashka.http-client/get babashka.http-client/post babashka.http-client/request
      babashka.http-client.websocket/websocket org.httpkit.server/run-server]]
   ["cli" "Command line arguments" #"(?i)\bcli\b|command.?line|args|argv|option pars"
    "babashka.cli."
    '[babashka.cli/parse-opts babashka.cli/parse-args babashka.cli/dispatch]]
   ["time" "Dates and times" #"(?i)\bdate|\btime\b|instant|duration"
    "java.time classes through interop."
    '[java.time.LocalDate java.time.Instant java.time.Duration java.time.format.DateTimeFormatter]]
   ["async" "Concurrency and channels" #"(?i)async|channel|go block|concurren"
    "clojure.core.async; future and promise work too."
    '[clojure.core.async/chan clojure.core.async/go clojure.core.async/<!! clojure.core.async/>!!
      clojure.core.async/thread clojure.core.async/alts!]]
   ["testing" "Tests and specs" #"(?i)\btest|spec\b|generative|property"
    "clojure.test, clojure.test.check, clojure.spec.alpha."
    '[clojure.test/deftest clojure.test/is clojure.test/run-tests clojure.test.check/quick-check
      clojure.spec.alpha/def clojure.spec.alpha/valid? clojure.spec.alpha/explain]]
   ["logging" "Logging" #"(?i)\blog"
    "taoensso.timbre or clojure.tools.logging."
    '[taoensso.timbre/info taoensso.timbre/set-min-level! clojure.tools.logging/info]]
   ["code" "Reading and rewriting Clojure code" #"(?i)rewrite|parse clojure|edamame|zipper"
    "rewrite-clj keeps whitespace and comments; edamame parses to data."
    '[rewrite-clj.zip/of-file rewrite-clj.zip/find-value rewrite-clj.zip/replace rewrite-clj.zip/root-string
      edamame.core/parse-string-all]]
   ["deps" "Dependencies and the classpath" #"(?i)\bdeps\b|depend|classpath|librar"
    "Built-in libraries need no :deps. Add others in bb.edn :deps or with add-deps."
    '[babashka.deps/add-deps babashka.classpath/add-classpath]]
   ["tasks" "bb.edn tasks" #"(?i)\btasks?\b|bb\.edn"
    "Define tasks under :tasks in bb.edn and run them with bb <task>."
    '[babashka.tasks/shell babashka.tasks/run babashka.tasks/clojure]]
   ["build" "Builds, jars and publishing" #"(?i)build|uberjar|\bjar\b|deploy|publish"
    "Run a tools.build build.clj with bb. Publish with io.github.babashka/deps-deploy in bb.edn :deps."
    '[clojure.tools.build.api/jar clojure.tools.build.api/uber]]
   ["ffi" "Calling C libraries" #"(?i)ffi|\bc lib|native lib|shared lib"
    "babashka.ffi."
    '[babashka.ffi/load-library babashka.ffi/defcfn babashka.ffi/cfn]]
   ["terminal" "Terminal input and UI" #"(?i)terminal|tui|jline|readline"
    "babashka.terminal and JLine (org.jline.*). For terminal UI apps add de.timokramer/charm.clj to bb.edn :deps."
    '[babashka.terminal/tty?]]
   ["databases" "Databases" #"(?i)sqlite|postgres|duckdb|database|\bsql\b|jdbc"
    "Not built in, and JDBC drivers do not work. Add io.github.babashka/babashka.sqlite, babashka.postgres or babashka.duckdb (built on babashka.ffi) to bb.edn :deps; see https://github.com/babashka/skills."
    []]
   ["watch" "Watching files" #"(?i)watch|filewatch|inotify"
    "Not built in: add io.github.babashka/filewatcher to bb.edn :deps."
    []]
   ["exit" "Exit codes" #"(?i)exit|status code"
    "Throw (ex-info \"message\" {:babashka/exit 2}) rather than calling System/exit."
    []]
   ["nrepl" "nREPL" #"(?i)nrepl|repl"
    "bb nrepl-server starts one. As a client: bb repl --connect [addr] -e '(code)', or nrepl.core in a script; the repl_connect tool here. Do not write a bencode client."
    []]])

(defn- hints-for [query]
  (seq (for [[n summary re hint] categories :when (re-find re query)]
         (str summary " (category " n "): " hint))))

(defn- category-list []
  (str "Categories (search one by name for its key functions):\n"
       (str/join "\n" (for [[n summary] categories] (str n " - " summary)))))

(defn- var-line [sym]
  (if (namespace sym)
    (do (find-or-require-ns (namespace sym))
        (let [m (nrepl-sci/lookup (str sym) "user")]
          (str sym (when-not m " (not found)")
               (when-let [a (:arglists m)] (str " " (pr-str a)))
               (when-let [d (first-line (:doc m))]
                 ;; markdown links cost context and say little here
                 (str "\n    " (-> d
                                  (str/replace #"\[([^\]]+)\]\(\S+\)" "$1")
                                  (str/replace #"\[\[([^\]]+)\]\]" "$1")))))))
    (str sym " (class; doc shows its members)")))

(defn- category-detail [[n summary _ hint syms]]
  (str "## " n ": " summary "\n" hint
       (when (seq syms)
         (str "\n\n" (str/join "\n" (map var-line syms))))
       "\n\nUse doc for details, or search with a regex for more."))

(declare search-all)

(defn tool-search [{:keys [query limit]}]
  (let [query (str/trim (str query))
        category (some #(when (= (str/lower-case query) (first %)) %) categories)]
    (cond
      (str/blank? query) (category-list)
      category (category-detail category)
      :else (search-all query limit))))

(defn- search-all [query limit]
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
      (get env-name))
  (-> (swap! envs assoc-in [env-name :used] (System/currentTimeMillis))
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

;; One evaluation at a time per environment; different environments run
;; side by side. A lock is {:permit :holder :deadline}: :holder says what
;; holds the permit ({:label :since :job}), for messages to those waiting,
;; and :deadline is when the running evaluation must stop. The deadline
;; lives in the lock, not in a closure over each eval's deadline, because
;; functions an evaluation defines keep the context they were defined in,
;; :interrupt-fn included: a function from an earlier eval_persist must
;; answer to the current deadline of its environment. Vars inherited from
;; the base context are shared by all environments; built-in ones are
;; read-only in a discarded eval, and a library var changed in one
;; environment while another discards an eval may be put back.
(defn- new-lock []
  {:permit (java.util.concurrent.Semaphore. 1)
   :holder (atom nil)
   :deadline (atom Long/MAX_VALUE)})

(defonce ^:private env-locks (atom {}))

(defn- env-lock [env-name]
  (-> (swap! env-locks #(if (contains? % env-name) % (assoc % env-name (new-lock))))
      (get env-name)))

(defn- check-deadline [deadline]
  (when (> (System/currentTimeMillis) @deadline)
    (throw (ex-info "Evaluation timed out" {::timeout true}))))

(defn- format-value [v]
  (binding [*print-length* 100 *print-level* 10]
    (let [s (pr-str v)]
      (if (< (count s) 100) s (with-out-str (pprint/pprint v))))))

(defn- now [] (System/currentTimeMillis))

(defn- timing
  "How long each phase took, for footers and timeout messages."
  [{:keys [wait prep run]}]
  (str/join ", " (cond-> []
                   (and wait (>= wait 50)) (conj (str wait " ms waiting for the eval lock"))
                   (and prep (>= prep 200)) (conj (str prep " ms preparing"))
                   run (conj (str run " ms running")))))

(def ^:dynamic *job*
  "The background job (an atom) the current evaluation runs for, or nil."
  nil)

(defn- code-chunks
  "code cut after each top-level form that has a position, so evaluation
  can go form by form and a timeout can say where it was. Each chunk is
  padded with newlines and spaces so line and column numbers stay those of
  code. The last positioned form keeps whatever follows it, so the value
  of the last chunk is the value of code. One chunk when code can't be read."
  [code]
  (try
    (let [starts (vec (cons 0 (keep-indexed (fn [i c] (when (= \newline c) (inc i))) code)))
          offset (fn [r c] (+ (starts (dec r)) (dec c)))
          located (keep meta (edamame/parse-string-all
                              code {:all true :read-cond :preserve
                                    :auto-resolve (constantly 'user)
                                    :readers (fn [_] identity)}))
          cuts (concat [0] (map #(offset (:end-row %) (:end-col %)) (butlast located)) [(count code)])]
      (vec (for [[[a b] {:keys [row]}] (map vector (partition 2 1 cuts) located)
                 :let [line (count (filter #(<= % a) starts))
                       col (- a (starts (dec line)))]]
             {:text (str (str/join (repeat (dec line) \newline))
                         (str/join (repeat col \space))
                         (subs code a b))
              :row row})))
    (catch Exception _ [{:text code}])))

(defn- eval-chunks
  "Evaluates code form by form from namespace start, noting each form's row
  in at. Returns {:val :ns} like sci/eval-string+."
  [ctx code start at]
  (let [chunks (code-chunks code)]
    (reduce (fn [{:keys [ns]} {:keys [text row]}]
              (reset! at row)
              (sci/eval-string+ ctx text {:ns ns}))
            {:ns start}
            (if (seq chunks) chunks [{:text code}]))))

(defn- run-eval
  "Evaluates code in ctx starting in namespace ns-sym, stopping it after
  timeout ms of running. With keep? false, evaluates with built-in vars
  read-only, restores the state of inherited vars afterwards (see
  save-state) and notes state-changing calls it can't vouch for. Returns
  the tool result. Waiting for the eval lock and preparing are timed
  separately from running, and messages say which took the time."
  [{:keys [ctx ns-sym code timeout keep? label on-ns file note lock after prepare]}]
  (let [asked (now)
        {:keys [permit holder deadline]} (or lock (new-lock))]
    (cond
      (exits-process? code)
      {:error? true
       :text (str "Refused: this code would end the process, and with it the MCP server"
                  " (System/exit, Runtime .exit/.halt or babashka.process/exec)."
                  " To signal failure, throw (ex-info \"message\" {:babashka/exit 1}) instead.")}

      (not (or
            ;; holding the lock, later requests for this env wait their turn
            (when (.tryAcquire ^java.util.concurrent.Semaphore permit)
              (progress/release!)
              true)
            (loop []
              (cond
                (.tryAcquire ^java.util.concurrent.Semaphore permit
                             200 java.util.concurrent.TimeUnit/MILLISECONDS) true
                (or (some-> *job* deref :cancel-at) (> (- (now) asked) timeout)) false
                :else (recur)))))
      {:error? true
       :text (str "Not started: waited " (- (now) asked) " ms for this environment's eval lock"
                  (when-let [{h :label since :since job :job} @holder]
                    (str ", which " h (some->> job deref :id (str " (job "))
                         (when job ")") " has held for " (- (now) since) " ms"))
                  ". One evaluation runs at a time in each environment; other environments"
                  " and isolated_eval are not blocked. Wait for it (eval_status), stop it"
                  " (eval_cancel), or use another env. An evaluation that timed out in a"
                  " blocking Java call can hold the lock until that call returns.")}

      (some-> *job* deref :cancel-at)
      (do (.release ^java.util.concurrent.Semaphore permit)
          {:error? true :text "Cancelled before it started."})

      :else
      (let [;; what depends on the environment's state is read now, holding its lock
            prepared (try (when prepare (prepare))
                          (catch Throwable e
                            (.release ^java.util.concurrent.Semaphore permit)
                            (throw e)))
            ctx (or (:ctx prepared) ctx)
            ns-sym (or (:ns-sym prepared) ns-sym)
            acquired (now)
            _ (reset! holder {:label label :since acquired :job *job*})
            phases (atom {:wait (- acquired asked)})
            run-start (promise)
            _ (reset! deadline Long/MAX_VALUE)
            ;; SCI calls this on every fn and loop entry, so even a busy loop stops
            run-ctx (cond-> (assoc ctx :interrupt-fn #(check-deadline deadline))
                      ;; built-in vars are read-only when restricted
                      (not keep?) (assoc :unrestricted false))
            saved (atom nil)
            at-row (atom nil)
            out-w (java.io.StringWriter.)
            err-w (java.io.StringWriter.)
            out-dropped (atom 0)
            err-dropped (atom 0)
            seen-out (atom 0)
            seen-err (atom 0)
            form-at (fn []
                      (when-let [row @at-row]
                        (str "line " row ": " (str/trim (nth (str/split-lines code) (dec row) "")))))
            _ (when *job* (swap! *job* assoc :out-w out-w :err-w err-w :form-at form-at
                                 :run-start run-start :deadline deadline))
            fut (future
                  (try
                    (reset! saved (when-not keep? (save-state ctx)))
                    (let [mutators (when-not keep? (mutators-in ctx ns-sym code))
                          t (now)]
                      (swap! phases assoc :prep (- t acquired))
                      (reset! deadline (+ t timeout))
                      (deliver run-start t)
                      (doto
                       (assoc
                       (with-captured-output*
                        (fn []
                          (let [start (or (sci/find-ns run-ctx ns-sym)
                                          (do (sci/eval-string* run-ctx (str "(require '" ns-sym ")"))
                                              (sci/find-ns run-ctx ns-sym)))
                                ;; without this, vars defined here would claim this file as theirs
                                {:keys [val ns]} (binding [*file* (or file "NO_SOURCE_PATH")]
                                                   (eval-chunks run-ctx code start at-row))]
                            (when on-ns (on-ns (ns-name ns)))
                            {:value (format-value val) :ns (ns-name ns)}))
                        (progress/capped-writer out-w out-dropped)
                        (progress/capped-writer err-w err-dropped))
                       :out (str out-w)
                       :err (str err-w)
                       :mutators mutators)
                       ;; still holding the lock, so the next request sees it
                       (#(when after (after %)))))
                    (finally
                      (reset! deadline Long/MAX_VALUE)
                      (when (realized? run-start)
                        (swap! phases assoc :run (- (now) @run-start)))
                      (some-> @saved restore-state!)
                      (reset! holder nil)
                      (.release ^java.util.concurrent.Semaphore permit))))
            ;; preparing gets its own allowance, running gets timeout plus a second to wind down
            last-report (atom (now))
            res (loop []
                  (let [r (deref fut 100 ::pending)
                        t (now)]
                    (when (and (= ::pending r) (>= (- t @last-report) progress/interval-ms))
                      (reset! last-report t)
                      (progress/report!
                       (- t asked)
                       (str (if (realized? run-start)
                              (str "running " (- t @run-start) " ms" (some->> (form-at) (str ", ")))
                              (str "preparing " (- t acquired) " ms"))
                            (let [o (progress/new-output out-w seen-out)
                                  e (progress/new-output err-w seen-err)]
                              (str (when (seq o) (str "\n" o))
                                   (when (seq e) (str "\n[stderr] " e)))))))
                    (cond
                      (not= ::pending r) r
                      (when-let [c (some-> *job* deref :cancel-at)] (> t (+ c 1000))) ::timeout
                      (and (realized? run-start) (> t (+ @run-start timeout 1000))) ::timeout
                      (and (not (realized? run-start)) (> t (+ acquired (max timeout 30000)))) ::timeout
                      :else (recur))))
            _ (when (= ::timeout res) (future-cancel fut))
            timed-out? (or (= ::timeout res)
                           (some #(::timeout (ex-data %)) (take-while some? (iterate ex-cause (:error res)))))
            ph (cond-> @phases
                 (and timed-out? (realized? run-start)) (assoc :run (- (now) @run-start))
                 (not (realized? run-start)) (assoc :prep (- (now) acquired)))]
        (if timed-out?
          {:error? true
           :ran? (realized? run-start)
           :text (str (if (some-> *job* deref :cancel-at) "Cancelled: " "Timed out: ")
                      (if (realized? run-start)
                        (str "the code ran " (:run ph) " ms and was stopped"
                             (when-not (some-> *job* deref :cancel-at) (str " (timeout_ms " timeout ")")) "."
                             (some->> (form-at) (str " It was in the form at ") (#(str % "."))))
                        (str "preparing the environment took " (:prep ph) " ms, so the code never started."))
                      " Time spent: " (timing ph) "."
                      " A blocking Java call that ignores interrupts may keep running"
                      " in the background and hold the eval lock."
                      (when (seq (str out-w)) (str "\n--- stdout so far ---\n" (truncate (str out-w))))
                      (when (seq (str err-w)) (str "\n--- stderr so far ---\n" (truncate (str err-w)))))}
          (let [{:keys [value out err error mutators]} res]
            {:error? (boolean error)
             :ran? true
             :ns (:ns value)
             :text (truncate
                    (str note
                         (some->> (progress/dropped-note "output" (+ @out-dropped @err-dropped))
                                  str/trim (#(str % "\n")))
                         (when (seq out) (str "--- stdout ---\n" out "\n"))
                         (when (seq err) (str "--- stderr ---\n" err "\n"))
                         (if error
                           (str "--- exception ---\n"
                                (.getName (class error)) ": " (ex-message error)
                                (when-let [d (not-empty (ex-data error))]
                                  (str "\n" (pr-str (dissoc d :sci.impl/callstack)))))
                           (str "--- value ---\n" (str/trimr (:value value))))
                         "\n--- " label (when-let [n (:ns value)] (str ", ns " n))
                         ", " (timing ph) " ---"
                         (when mutators
                           (str "\nNote: this code uses " (str/join ", " mutators) "."
                                " Discarding restores var roots and the atoms, volatiles and"
                                " multimethods vars hold directly, and built-in vars are"
                                " read-only here, but other state it reaches (nested atoms,"
                                " refs, agents, protocol extensions, Java objects, files) may"
                                " have changed for good."))))}))))))

;; bounds on what an environment's log keeps
(def ^:private max-log-entries 2000)
(def ^:private max-log-chars 1000000)

(defn- trim-log
  "log within max-log-entries and max-log-chars, dropping the oldest failed
  entries first, then the oldest. The newest entry stays. Returns
  [log dropped-count]."
  [log]
  (loop [log log dropped 0]
    (if (or (<= (count log) 1)
            (and (<= (count log) max-log-entries)
                 (<= (reduce + (map (comp count :code) log)) max-log-chars)))
      [log dropped]
      (let [i (or (first (keep-indexed (fn [i e] (when-not (:end-ns e) i)) (pop log))) 0)]
        (recur (into (subvec log 0 i) (subvec log (inc i))) (inc dropped))))))

(defn trimmed-note
  "Says how many of env-name's oldest evals its log dropped, or nil."
  [env-name]
  (when-let [n (get-in @envs [env-name :trimmed])]
    (str " The log keeps at most " max-log-entries " evals and " max-log-chars
         " chars of code, so its " n " oldest (failed ones first) were dropped.")))

(defn- log-eval!
  "Appends a persistent evaluation to env-name's fiddle log: the code, the
  namespace it started in and the one it ended in (nil when it failed)."
  [env-name entry]
  (swap! envs update env-name
         (fn [e]
           (let [[log dropped] (trim-log (conj (vec (:log e)) entry))]
             (cond-> (assoc e :log log)
               (pos? dropped) (update :trimmed (fnil + 0) dropped))))))

;;;; what outlives this server process: env logs and job results on disk

(defonce ^:private started-at (java.time.LocalDateTime/now))

(defn- sessions-root []
  (io/file (System/getProperty "java.io.tmpdir") "bb-mcp"))

(defonce ^:private session-dir
  (delay
    (let [d (io/file (sessions-root)
                     (str (.format started-at (java.time.format.DateTimeFormatter/ofPattern "yyyyMMdd-HHmmss"))
                          "-" (subs (str (java.util.UUID/randomUUID)) 0 8)))]
      (.mkdirs d)
      d)))

;; bounds on the temp files: other servers' sessions are deleted once idle
;; for max-session-age-ms, or, idle for an hour, when there are more than
;; max-sessions or they take more than max-sessions-bytes. Each session
;; keeps at most max-env-files env logs.
(def ^:private max-session-age-ms (* 7 24 60 60 1000))
(def ^:private max-sessions 10)
(def ^:private max-sessions-bytes (* 100 1024 1024))
(def ^:private max-env-files 50)

(defn- delete-tree! [^java.io.File f]
  (doseq [x (reverse (file-seq f))] (.delete ^java.io.File x)))

(defn- prune-sessions!
  "Applies the bounds above to the temp files, this session's included."
  []
  (try
    (let [t (System/currentTimeMillis)
          info (fn [d] (let [fs (filter #(.isFile ^java.io.File %) (file-seq d))]
                         {:dir d
                          :touched (reduce max (.lastModified ^java.io.File d) (map #(.lastModified ^java.io.File %) fs))
                          :bytes (reduce + 0 (map #(.length ^java.io.File %) fs))}))
          others (->> (.listFiles (sessions-root))
                      (filter #(and (.isDirectory ^java.io.File %) (not= % @session-dir)))
                      (map info)
                      (sort-by :touched >))
          idle? #(> (- t (:touched %)) (* 60 60 1000))
          own (:bytes (info @session-dir))]
      (loop [[s & more :as kept] (reverse others) ; oldest first
             n (count others)
             bytes (+ own (reduce + 0 (map :bytes others)))]
        (when s
          (if (or (> (- t (:touched s)) max-session-age-ms)
                  (and (idle? s) (or (> n max-sessions) (> bytes max-sessions-bytes))))
            (do (delete-tree! (:dir s))
                (recur more (dec n) (- bytes (:bytes s))))
            (recur more n bytes))))
      (doseq [f (drop max-env-files
                      (sort-by #(.lastModified ^java.io.File %) >
                               (.listFiles (io/file @session-dir "envs"))))]
        (.delete ^java.io.File f)))
    (catch Exception _ nil)))

(defonce ^:private last-prune (atom 0))

(defn maybe-prune!
  "Prunes at most once an hour."
  []
  (let [t (System/currentTimeMillis)
        prev @last-prune]
    (when (and (> (- t prev) (* 60 60 1000)) (compare-and-set! last-prune prev t))
      (prune-sessions!))))

(defn shutdown!
  "Removes what only this server process needs: its job results, and its
  session directory when it holds no env logs."
  []
  (try
    (when (realized? session-dir)
      (delete-tree! (io/file @session-dir "jobs"))
      (when (empty? (seq (.listFiles (io/file @session-dir "envs"))))
        (delete-tree! @session-dir)))
    (catch Exception _ nil)))

(defn- safe-name [s] (str/replace (str s) #"[^A-Za-z0-9_.-]" "_"))

(defn- session-file
  "A file in this server's session directory, its folder created."
  [& parts]
  (let [f (apply io/file @session-dir parts)]
    (.mkdirs (.getParentFile f))
    f))

(declare script-text)

(defn- save-env!
  "Writes env-name's successful eval_persist calls to the session
  directory, so a restarted server can env_load them."
  [env-name]
  (try
    (let [entries (filter :end-ns (get-in @envs [env-name :log]))]
      (when (seq entries)
        (maybe-prune!)
        (spit (session-file "envs" (str (safe-name env-name) ".clj"))
              (script-text env-name entries
                           (str "Saved after each eval_persist; env_load {path, env: "
                                (pr-str env-name) "} restores it.")))))
    (catch Exception _ nil)))

(defn- server-note
  "Where this server keeps env logs, and saved envs of earlier servers."
  []
  (let [earlier (->> (.listFiles (sessions-root))
                     (filter #(and (.isDirectory ^java.io.File %) (not= % @session-dir)))
                     (sort-by #(.getName ^java.io.File %) #(compare %2 %1))
                     (keep (fn [d] (let [fs (sort (keep #(let [n (.getName ^java.io.File %)]
                                                            (when (str/ends-with? n ".clj") n))
                                                         (.listFiles (io/file d "envs"))))]
                                     (when (seq fs) (str (.getPath (io/file d "envs")) ": " (str/join ", " fs))))))
                     (take 3))]
    (str "This server started " (.format started-at (java.time.format.DateTimeFormatter/ofPattern "yyyy-MM-dd HH:mm:ss"))
         ". Environments and jobs live only as long as it; each environment's eval_persist log is saved under "
         (.getPath (io/file @session-dir "envs")) "."
         (when (seq earlier)
           (str "\nSaved by earlier servers (env_load {path, env} restores one):\n"
                (str/join "\n" earlier))))))

;;;; diagnostics: tool calls in flight, logged to stderr and server.log

;; request id -> {:name :what :started :job}, for list_envs and the log
(defonce calls (atom {}))

(def ^:private max-log-bytes 1000000)

(defn log!
  "Writes a timestamped line to stderr, which MCP clients keep in their
  server logs, and to server.log in the session directory (the previous
  1 MB kept as server.log.1)."
  [& parts]
  (let [line (str "[bb mcp " (.format (java.time.LocalTime/now)
                                      (java.time.format.DateTimeFormatter/ofPattern "HH:mm:ss"))
                  "] " (apply str parts))]
    (try (.println System/err line) (catch Exception _ nil))
    (try
      (let [f (session-file "server.log")]
        (locking calls
          (when (> (.length f) max-log-bytes)
            (let [old (io/file (.getParentFile f) "server.log.1")]
              (.delete old)
              (.renameTo f old)))
          (spit f (str line "\n") :append true)))
      (catch Exception _ nil))))

(defn call-label
  "A short description of a tool call for the log: its name and the env,
  path or job it names."
  [tool-name args]
  (str tool-name
       (let [{:keys [env path id name]} args]
         (cond env (str " (env " env ")")
               path (str " (" path ")")
               id (str " (job " id ")")
               (and name (str/starts-with? tool-name "repl_")) (str " (" name ")")))))

(defn calls-note
  "The tool calls running now, or nil."
  []
  (when-let [cs (seq (sort-by (comp :started val)
                              (remove #(identical? *job* (:job (val %))) @calls)))]
    (str "\nTool calls running now:\n"
         (str/join "\n" (for [[id {:keys [what started job]}] cs
                              :let [form-at (some-> job deref :form-at)]]
                          (str "  request " id ": " what ", " (- (now) started) " ms"
                               (some->> (when form-at (form-at)) (str ", in the form at "))))))))

;;;; idle environments are dropped; their logs stay on disk for env_load

(def ^:private max-envs 32)
(def ^:private max-idle-ms (* 12 60 60 1000))

;; dropped environment name -> {:path :at}, the 50 most recent
(defonce ^:private evicted (atom {}))

(defn- evict-envs!
  "Drops environments idle for max-idle-ms, and the least recently used
  beyond max-envs counting incoming, which is about to be used. Never one
  that is running an eval."
  [incoming]
  (let [t (now)
        es @envs
        busy? #(some-> (get @env-locks %) :holder deref)
        candidates (->> es
                        (remove (fn [[n _]] (or (= n incoming) (busy? n))))
                        (sort-by (fn [[_ e]] (or (:used e) 0))))
        excess (- (count (assoc es incoming nil)) max-envs)
        victims (distinct (concat (map key (take (max 0 excess) candidates))
                                  (keep (fn [[n e]] (when (> (- t (or (:used e) t)) max-idle-ms) n))
                                        candidates)))]
    (doseq [n victims]
      (let [saved? (seq (filter :end-ns (get-in @envs [n :log])))]
        (swap! envs dissoc n)
        (swap! env-locks dissoc n)
        (when saved?
          (swap! evicted (fn [m]
                           (let [m (assoc m n {:at t :path (.getPath (io/file @session-dir "envs" (str (safe-name n) ".clj")))})]
                             (into {} (take-last 50 (sort-by (comp :at val) m)))))))))))

(defn- evicted-note []
  (when-let [es (seq (sort-by key @evicted))]
    (str "\nDropped after " (quot max-idle-ms 3600000) " h idle or past " max-envs
         " environments (env_load {path, env} restores one):\n"
         (str/join "\n" (for [[n {:keys [path]}] es] (str "  " n ": " path))))))

;;;; one-time tips appended to results

(defonce hints? (atom true))

(defn- tip!
  "Returns tip text the first time tip k comes up in env-name, else nil."
  [env-name k text]
  (when (and @hints? (not (contains? (get-in @envs [env-name :tips]) k)))
    (swap! envs update-in [env-name :tips] (fnil conj #{}) k)
    (str "\ntip: " text)))

(defn- def-names-in
  "Names that top-level def-like forms in code define (a cheap regex scan)."
  [code]
  (set (map second (re-seq #"\(\s*def(?:n-?|macro|multi|once|)\s+(?:\^\S+\s+)*([^\s()\[\]{}\"]+)" (or code "")))))

(defn- persist-tip [env-name code]
  (let [earlier (butlast (filter :end-ns (get-in @envs [env-name :log])))
        redefined (when (seq earlier)
                    (seq (filter (set (mapcat (comp def-names-in :code) earlier))
                                 (def-names-in code))))]
    (cond
      redefined
      (tip! env-name :source
            (str "source {symbol: " (pr-str (first redefined)) ", env: " (pr-str env-name)
                 "} shows the current definition, not the first one."))
      (>= (count earlier) 2)
      (tip! env-name :export
            "export_script {vars: [...]} previews just the code those vars need; add main and path to write a runnable script."))))

(defn- add-text [res s]
  (cond (nil? s) res
        (string? res) (str res s)
        (map? res) (update res :text str s)
        :else res))

(defn- eval-in-env [{:keys [code env ns timeout_ms]} keep? & [{:keys [file before]}]]
  (let [fix (when-not file (repair/repair code))
        code (or (:code fix) code)
        env-name (or env "default")
        _ (evict-envs! env-name)
        _ (swap! evicted dissoc env-name)
        start-ns (volatile! nil)
        res (run-eval {:prepare (fn []
                                  (when before (before))
                                  (let [{:keys [ctx] :as e} (env! env-name)]
                                    (vreset! start-ns (symbol (or ns (:ns e))))
                                    {:ctx (if keep? ctx (sci/fork ctx))
                                     :ns-sym @start-ns}))
                       :code code
                       :file file
                       :note (some-> fix repair/note)
                       :timeout (or timeout_ms 30000)
                       :keep? keep?
                       :label (str "env " env-name (when-not keep? ", changes discarded"))
                       :lock (env-lock env-name)
                       ;; log while the env's lock is held
                       :after (when keep?
                                (fn [{:keys [error value]}]
                                  (log-eval! env-name {:code code :ns @start-ns
                                                       :end-ns (when-not error (:ns value))
                                                       :file file})
                                  (when-not error (save-env! env-name))))
                       :on-ns (when (and keep? (nil? ns))
                                #(swap! envs assoc-in [env-name :ns] %))})]
    (cond-> res
      (and keep? (:ran? res) (not (:error? res)) (not file))
      (add-text (persist-tip env-name code)))))

;;;; background jobs: an eval that returns at once and is polled

(defonce ^:private jobs (atom {}))
(defonce ^:private job-counter (atom 0))

(defn- job-state [{:keys [result cancel-at]}]
  (cond result "finished" cancel-at "cancelling" :else "running"))

(defn- start-job
  "Runs f, a thunk returning a tool result, in the background. Returns
  the message naming the job."
  [label f]
  (let [id (str (swap! job-counter inc))
        job (atom {:id id :label label :started (now)
                   :seen-out (atom 0) :seen-err (atom 0)})]
    ;; keep the 20 most recent jobs, and their result files
    (let [old (str (- (parse-long id) 20))]
      (swap! jobs (fn [m] (dissoc (assoc m id job) old)))
      (.delete (io/file @session-dir "jobs" (str old ".log"))))
    (binding [*job* job
              ;; the tool call returns now, so its progress token is done
              progress/*report* nil]
      (future
        (let [r (try (f) (catch Throwable e {:error? true :text (str "Error: " (ex-message e))}))
              log (session-file "jobs" (str id ".log"))]
          ;; the result holds what is shown from now on: let the buffers go
          (swap! job #(-> % (assoc :result r :finished (now))
                          (dissoc :out-w :err-w :form-at :run-start :deadline :cancel!)))
          (try (spit log (str "Job " id " (" label ")\n" (if (map? r) (:text r) r) "\n"))
               (catch Exception _ nil)))))
    (str "Started job " id " (" label "). eval_status with id " (pr-str id)
         " shows its output so far; eval_cancel stops it. Its result is also written to "
         (.getPath (io/file @session-dir "jobs" (str id ".log"))) ".")))

(defn background
  "Runs (f args) now, or as a background job when args has :background."
  [args label f]
  (if (:background args)
    (start-job label #(f (update args :timeout_ms (fnil identity 600000))))
    (f args)))

(defn tool-eval [args]
  (background args (str "eval in env " (or (:env args) "default")) #(eval-in-env % false)))

(defn tool-eval-persist [args]
  (background args (str "eval_persist in env " (or (:env args) "default")) #(eval-in-env % true)))

(declare isolated-eval)

(defn tool-isolated-eval [args]
  (background args "isolated_eval" isolated-eval))

(defn- isolated-eval [{:keys [code ns timeout_ms]}]
  (let [fix (repair/repair code)]
    (run-eval {:ctx (sci/fork (base-ctx))
               :ns-sym (symbol (or ns "user"))
               :code (or (:code fix) code)
               :note (some-> fix repair/note)
               :timeout (or timeout_ms 30000)
               :keep? false
               :label "fresh environment, discarded"})))

(defn tool-eval-status [{:keys [id wait_ms]}]
  (progress/release!)
  (if-not id
    (if-let [js (seq (sort-by #(parse-long (key %)) @jobs))]
      (str (str/join "\n" (for [[id j] js :let [{:keys [label started finished] :as v} @j]]
                            (str id ": " label ", " (job-state v) ", "
                                 (- (or finished (now)) started) " ms")))
           (calls-note))
      (str "No background jobs. Pass background true to eval, eval_persist, isolated_eval or run_script."
           (calls-note) "\n" (server-note)))
    (if-let [job (@jobs (str id))]
      (let [wait-until (+ (now) (min (or wait_ms 0) 60000))]
        ;; long-poll: return early when the job finishes
        (while (and (not (:result @job)) (< (now) wait-until))
          (Thread/sleep 100))
        (let [{:keys [label started finished result out-w err-w form-at run-start seen-out seen-err] :as j} @job]
          (if result
            (update result :text #(str "Job " id " (" label ") finished after "
                                       (- finished started) " ms.\n" %))
            (let [o (some-> out-w (progress/new-output seen-out))
                  e (some-> err-w (progress/new-output seen-err))]
              {:text (str "Job " id " (" label ") " (job-state j) ", "
                          (- (now) started) " ms"
                          (if (and run-start (realized? run-start))
                            (some->> (form-at) (str ", in the form at "))
                            ", waiting for the eval lock or preparing")
                          "."
                          (when (seq o) (str "\n--- new stdout ---\n" (truncate o)))
                          (when (seq e) (str "\n--- new stderr ---\n" (truncate e))))}))))
      {:error? true :text (str "No job " id ". eval_status without id lists them.")})))

(defn cancel!
  "Asks the evaluation or process that job (an atom) runs to stop."
  [job]
  (swap! job assoc :cancel-at (now))
  (if-let [cancel! (:cancel! @job)]
    (cancel!)
    (some-> (:deadline @job) (reset! 0))))

(defn- env-locked
  "f, a tool reading an environment, run while holding that environment's
  lock, so it sees what earlier requests did. It waits up to 10 s."
  [f]
  (fn [{:keys [env] :as args}]
    (let [env-name (or env "default")
          {:keys [^java.util.concurrent.Semaphore permit holder]} (get @env-locks env-name)]
      (cond
        ;; never evaluated in: nothing to wait for
        (nil? permit) (f args)
        (.tryAcquire permit 10000 java.util.concurrent.TimeUnit/MILLISECONDS)
        (try (f args) (finally (.release permit)))
        :else
        {:error? true
         :text (str "Environment " env-name " is busy"
                    (when-let [{h :label since :since} @holder]
                      (str " with " h " for " (- (now) since) " ms"))
                    ". Try again when it finishes, or stop it with eval_cancel"
                    " (list_envs shows what is running).")}))))

(declare tool-source-in-env)

(defn- tool-source-locked [args]
  (if (:env args)
    ((env-locked tool-source-in-env) args)
    (tool-source-in-env args)))

(defn tool-eval-cancel [{:keys [id]}]
  (if-let [job (@jobs (str id))]
    (if (:result @job)
      (str "Job " id " had already finished.")
      (do (cancel! job)
          ;; give it a moment to stop and report
          (tool-eval-status {:id id :wait_ms 3000})))
    {:error? true :text (str "No job " id ".")}))

(defn tool-list-envs [_]
  (let [es @envs]
    (str (if (seq es)
           (str/join "\n" (for [[n {:keys [ns log]}] (sort-by key es)
                                :let [h @(:holder (env-lock n))]]
                            (str n " (ns " ns ", " (count (filter :end-ns log)) " logged evals"
                                 (when h (str ", busy: " (:label h) " for " (- (now) (:since h)) " ms"))
                                 ")")))
           "No environments yet. eval and eval_persist create \"default\" on first use.")
         (evicted-note)
         (calls-note)
         "\n" (server-note) " Server log: " (.getPath (io/file @session-dir "server.log")) ".")))

;;;; fiddle log: what eval_persist did, replayable as a script

(defn- log-of [env-name]
  (or (get-in @envs [env-name :log])
      (throw (ex-info (str "No evals logged in environment " (pr-str env-name) "."
                           " eval_persist logs its code; eval and isolated_eval do not.")
                      {}))))

(declare log-forms defined-names)

(defn- env-overview
  "What env-name's log defines, how many evals failed, and what changed
  since the last export_script that wrote a file."
  [env-name log]
  (let [names-in (fn [entries]
                   (distinct (for [f (log-forms (filter :end-ns entries))
                                   :when (= :var (first (:key f)))
                                   n (defined-names (:node f))]
                               n)))
        {:keys [count path]} (get-in @envs [env-name :exported])
        since (when count (drop count log))]
    (str "Defines: " (or (not-empty (str/join ", " (names-in log))) "nothing yet") "."
         (let [n (clojure.core/count (remove :end-ns log))]
           (when (pos? n) (str " " n " failed evals.")))
         (if path
           (str " Since the last export (" path "): "
                (if (seq since)
                  (str (clojure.core/count since) " evals"
                       (when-let [ns (seq (names-in since))]
                         (str ", (re)defining " (str/join ", " ns))) ".")
                  "no changes."))
           " Not exported to a file yet."))))

(defn tool-env-history [{:keys [env]}]
  (let [env-name (or env "default")
        log (log-of env-name)]
    (str (env-overview env-name log) "\n"
         "Fiddle log of environment " env-name ", oldest first. export_script writes the"
         " successful entries as a script; failed ones are left out, though forms"
         " before the failure did take effect." (trimmed-note env-name) "\n\n"
         (str/join "\n\n"
                   (map-indexed
                    (fn [i {:keys [code ns end-ns file]}]
                      (str "[" (inc i) "] ns " ns
                           (when (and end-ns (not= ns end-ns)) (str " -> " end-ns))
                           (when-not end-ns " FAILED")
                           (when file (str " (loaded from " file ")"))
                           "\n" (str/trim code)))
                    log)))))

(def ^:private export-marker ";; Exported from a bb mcp environment")

(defn- strip-script-header
  "code without a shebang line and the header export_script writes, so loading an
  exported script and exporting it again does not stack headers."
  [code]
  (let [lines (str/split-lines code)
        lines (if (some-> (first lines) (str/starts-with? "#!")) (rest lines) lines)
        lines (if (some-> (first lines) (str/starts-with? export-marker))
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
                          (str export-marker " (" (pr-str env-name) ") on "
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

;;;; export manifest: what a script defines and what it runs when loaded

(def ^:private effect-names
  '#{slurp spit println prn print printf pr pprint shell sh exec process
     future pmap load-file add-deps sleep tap>})

(def ^:private effect-nss
  #{"fs" "babashka.fs" "http" "babashka.http-client" "client" "curl" "babashka.curl"
    "p" "proc" "process" "babashka.process" "io" "clojure.java.io" "shell"
    "clojure.java.shell" "jdbc" "sql" "sqlite" "babashka.sqlite" "Thread" "System"})

(defn- effects
  "Calls in node that may have side effects (a name heuristic)."
  [n]
  (sort (map str (filter (fn [sym]
                           (let [nm (name sym)]
                             (or (str/ends-with? nm "!")
                                 (effect-names (symbol nm))
                                 (effect-nss (namespace sym)))))
                         (form-symbols* n)))))

(def ^:private fn-heads '#{fn fn* partial comp memoize constantly complement juxt})

(defn- snippet [n]
  (let [l (str/trim (first (str/split-lines (node/string n))))]
    (if (> (count l) 80) (str (subs l 0 77) "...") l)))

(defn- manifest
  "What the script built from entries defines, sets up and runs when
  loaded, with calls that may have side effects flagged. selected holds
  the names asked for with vars or main, or is nil for a whole-log export."
  [entries selected]
  (let [forms (remove #(node/whitespace-or-comment? (:node %)) (log-forms entries))
        kinds (for [{:keys [node key]} forms
                    :let [[head nm init] (form-parts node)
                          hn (some-> (sym-of head) name)
                          names (when (= :var (first key)) (defined-names node))
                          init-head (some-> init form-parts first sym-of name symbol)]]
                (cond
                  (str/starts-with? (node/string node) "(when (= *file*") [:entry]
                  (loading-heads hn) [:setup node]
                  (and names (#{"def" "defonce"} hn) init-head (not (fn-heads init-head)))
                  [:def (first names) node node]
                  names [:def (first names) nil node]
                  (or (extending-heads hn) (str/starts-with? (str hn) "def")) [:other]
                  :else [:run node]))
        defs (keep (fn [[k nm]] (when (= :def k) nm)) kinds)
        sel (set (map #(symbol (name (symbol %))) selected))
        def-nodes (for [[k nm _ n] kinds :when (= :def k)] [nm n])
        users (fn [d] (for [[nm n] def-nodes
                            :when (and (not= nm d) (contains? (form-symbols n) d))]
                        nm))
        main-node (some (fn [[nm n]] (when (and (sel nm) (= "main" (name nm))) n)) def-nodes)
        variadic? (some->> main-node node/string (re-find #"\[[^\]]*&"))
        runs (for [[k a b] kinds
                   :let [n (case k :run a :def b nil)]
                   :when n]
               (str "  " (snippet n)
                    (when-let [es (seq (effects n))]
                      (str "  [may have side effects: " (str/join ", " es) "]"))))
        setup (for [[k n] kinds :when (= :setup k)] (snippet n))]
    (str "--- manifest ---\n"
         (if selected
           (str "selected: " (str/join ", " (filter sel defs))
                "\ndependencies pulled in: "
                (or (not-empty (str/join ", " (for [d (remove sel defs)]
                                                 (str d (when-let [us (seq (users d))]
                                                          (str " (used by " (str/join ", " us) ")"))))))
                    "none"))
           (str "definitions: " (or (not-empty (str/join ", " defs)) "none")))
         (when (seq setup) (str "\nsetup: " (str/join "; " setup)))
         "\nruns when loaded"
         (if (seq runs)
           (str " (besides definitions):\n" (str/join "\n" runs))
           ": definitions only")
         (when (some #(= [:entry] %) kinds)
           (str "\nentry: when bb runs the file, calls (apply main *command-line-args*)"
                (when (and main-node (not variadic?))
                  (str "\nwarning: main takes no & args, so running the file with arguments"
                       " throws an arity error. Use (defn main [& args] ...)."))))
         "\n")))

(defn tool-export-script [{:keys [env path last_def_only overwrite vars main]}]
  (let [env-name (or env "default")
        vars (cond-> (vec vars) (and main (not (some #{main} vars))) (conj main))
        entries (filter :end-ns (log-of env-name))
        _ (when (empty? entries)
            (throw (ex-info (str "Environment " env-name " has no successful eval_persist calls to export.") {})))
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
        summary (str summary (trimmed-note env-name))
        text (script-text env-name entries summary)
        manifest (manifest entries (not-empty vars))]
    (if-not path
      (str manifest "--- script ---\n" text "\n;; --- preview only, nothing written. Pass path to write it; a relative"
           " path resolves against " (System/getProperty "user.dir") " ---")
      (let [f (io/file path)]
        (if (and (.exists f) (not overwrite))
          {:error? true
           :text (str (.getAbsolutePath f) " exists. Pass overwrite=true to replace it.")}
          (let [dir (.getParentFile (.getAbsoluteFile f))
                new-dir? (not (.exists dir))
                replaced? (.exists f)]
            (.mkdirs dir)
            (spit f text)
            (swap! envs update env-name assoc :exported
                   {:count (count (get-in @envs [env-name :log])) :path (.getAbsolutePath f)})
              (str "Wrote " (count (str/split-lines text)) " lines to " (.getAbsolutePath f)
                   (cond replaced? " (replaced the existing file)"
                         new-dir? (str " (created folder " dir ")"))
                   ". Relative paths resolve against the server's working directory, "
                   (System/getProperty "user.dir") ". " summary
                   " Run it with: bb " (.getPath f)
                   "\nThe environment is unchanged. Remember that eval discards REPL state but"
                   " not side effects such as files it wrote.\n"
                   manifest
                   (tip! env-name :run-script
                         (str "run_script {path: " (pr-str (.getAbsolutePath f))
                              "} runs it in a fresh bb process to check it.")))))))))

(defn tool-env-load [{:keys [env path replace timeout_ms]}]
  (let [env-name (or env "default")
        f (io/file path)]
    (cond
      (not (.isFile f))
      {:error? true :text (str "No file " (.getAbsolutePath f) ".")}

      :else
      (eval-in-env {:code (strip-script-header (slurp f))
                    :env env-name
                    :timeout_ms (or timeout_ms 120000)}
                   true
                   {:file (.getAbsolutePath f)
                    ;; checked holding the env's lock, after earlier requests
                    :before #(if (and (contains? @envs env-name) (not replace))
                               (throw (ex-info (str "Environment " env-name " already exists. Pass replace=true"
                                                    " to start it over from the file, or name a new env.") {}))
                               (swap! envs dissoc env-name))}))))

;;;; tool table

(def tools
  [{:name "search"
    :description "Catch-all search of this bb's namespaces, vars (names and docstrings) and Java classes, plus task hints. Start here. Query is a case-insensitive regex or text; empty lists task categories, a category name shows its key functions."
    :inputSchema {:type "object"
                  :properties {:query {:type "string" :description "e.g. \"json\", \"parse.*date\""}
                               :limit {:type "integer" :description "Per section (default 20)"}}}
    :fn tool-search}
   {:name "apropos"
    :description "Vars whose name matches a case-insensitive regex, with their first docstring line."
    :inputSchema {:type "object"
                  :properties {:query {:type "string"}
                               :ns {:type "string" :description "Only this namespace"}
                               :search_docs {:type "boolean" :description "Match docstrings instead"}
                               :limit {:type "integer" :description "Default 50"}}
                  :required ["query"]}
    :fn tool-apropos}
   {:name "find_doc"
    :description "Full docs of every var whose docstring matches a regex (clojure.repl/find-doc)."
    :inputSchema {:type "object"
                  :properties {:query {:type "string"}
                               :limit {:type "integer" :description "Default 25"}}
                  :required ["query"]}
    :fn tool-find-doc}
   {:name "doc"
    :description "Docs for a var, macro, special form, namespace or Java class. Loads bundled namespaces as needed."
    :inputSchema {:type "object"
                  :properties {:symbol {:type "string" :description "e.g. clojure.string/split, babashka.fs, java.time.Instant"}
                               :ns {:type "string" :description "For aliases and unqualified symbols (default user)"}}
                  :required ["symbol"]}
    :fn tool-doc}
   {:name "source"
    :description "Source of a var. With env, the latest eval_persist definition in that environment. Built-in vars need network (bb fetches library jars); otherwise returns file and line."
    :inputSchema {:type "object"
                  :properties {:symbol {:type "string" :description "e.g. babashka.fs/glob, or my-fn with env"}
                               :env {:type "string" :description "Environment whose eval_persist log to read"}
                               :timeout_ms {:type "integer" :description "Default 60000"}}
                  :required ["symbol"]}
    :fn tool-source-locked}
   {:name "list_namespaces"
    :description "Loaded namespaces with their first docstring line."
    :inputSchema {:type "object"
                  :properties {:filter {:type "string"}}}
    :fn tool-list-namespaces}
   {:name "ns_publics"
    :description "Public vars of a namespace with arglists and first docstring line."
    :inputSchema {:type "object"
                  :properties {:ns {:type "string"}
                               :filter {:type "string"}}
                  :required ["ns"]}
    :fn tool-ns-publics}
   {:name "list_classes"
    :description "Java classes bb includes. Interop works only with these."
    :inputSchema {:type "object"
                  :properties {:filter {:type "string" :description "Regex, e.g. java.time"}
                               :limit {:type "integer" :description "Default 200"}}}
    :fn tool-list-classes}
   {:name "complete"
    :description "REPL completions for a prefix."
    :inputSchema {:type "object"
                  :properties {:prefix {:type "string" :description "e.g. \"str/sp\", \"java.time.\""}
                               :ns {:type "string" :description "For aliases (default user)"}}
                  :required ["prefix"]}
    :fn tool-complete}
   {:name "eval"
    :description "Run code against an environment, then discard its changes: for trying things. Defs, requires, var roots and atoms held by vars are restored and built-ins are read-only. Not undone: files written, processes started, deeper state."
    :inputSchema {:type "object"
                  :properties {:code {:type "string" :description "Forms; the last value is returned"}
                               :env {:type "string" :description "Environment to start from (default \"default\")"}
                               :ns {:type "string" :description "Default: the environment's current namespace"}
                               :timeout_ms {:type "integer" :description "Default 30000; 600000 in the background"}
                               :background {:type "boolean" :description "Return a job id at once; poll with eval_status"}}
                  :required ["code"]}
    :fn tool-eval}
   {:name "eval_persist"
    :description "Run code and keep its changes in a named environment, REPL style, logged for export_script. Environments are isolated; lookup tools other than source don't see them: eval (doc my-fn). Check with eval so checks stay out of the export."
    :inputSchema {:type "object"
                  :properties {:code {:type "string" :description "Forms; the last value is returned"}
                               :env {:type "string" :description "Default \"default\""}
                               :ns {:type "string" :description "Default: the environment's current namespace"}
                               :timeout_ms {:type "integer" :description "Default 30000; 600000 in the background"}
                               :background {:type "boolean" :description "Return a job id at once; poll with eval_status"}}
                  :required ["code"]}
    :fn tool-eval-persist}
   {:name "isolated_eval"
    :description "Run code in a fresh environment (bb as it started) and throw it away. Sees nothing from eval_persist."
    :inputSchema {:type "object"
                  :properties {:code {:type "string" :description "Forms; the last value is returned"}
                               :ns {:type "string" :description "Default user"}
                               :timeout_ms {:type "integer" :description "Default 30000; 600000 in the background"}
                               :background {:type "boolean" :description "Return a job id at once; poll with eval_status"}}
                  :required ["code"]}
    :fn tool-isolated-eval}
   {:name "eval_status"
    :description "Output so far, current form and elapsed time of a background eval, or its result once done. Without id, lists jobs."
    :inputSchema {:type "object"
                  :properties {:id {:type "string"}
                               :wait_ms {:type "integer" :description "Wait up to this long (max 60000) for it to finish first"}}}
    :fn tool-eval-status}
   {:name "eval_cancel"
    :description "Stop a background eval."
    :inputSchema {:type "object"
                  :properties {:id {:type "string"}}
                  :required ["id"]}
    :fn tool-eval-cancel}
   {:name "list_envs"
    :description "Environments and their current namespace."
    :inputSchema {:type "object" :properties {}}
    :fn tool-list-envs}
   {:name "env_history"
    :description "An environment's eval_persist log, in order: code, namespace and failures."
    :inputSchema {:type "object"
                  :properties {:env {:type "string" :description "Default \"default\""}}}
    :fn (env-locked tool-env-history)}
   {:name "export_script"
    :description "Export a runnable script, or preview selected vars, from a named environment. With vars or main, only the code they need, else every successful eval_persist in order. Returns a manifest (selected vars, dependencies, code that runs at load) and the text, or writes path."
    :inputSchema {:type "object"
                  :properties {:env {:type "string" :description "Default \"default\""}
                               :path {:type "string" :description "File to write, relative to the server's working directory"}
                               :last_def_only {:type "boolean" :description "Keep only the last definition of each var (best effort)"}
                               :overwrite {:type "boolean" :description "Replace an existing file (default false)"}
                               :main {:type "string" :description "Entry function, e.g. \"main\" for (defn main [& args] ...); exports what it needs and ends with (apply main *command-line-args*)"}
                               :vars {:type "array" :items {:type "string"}
                                      :description "Only these vars, with the definitions they use and their requires, e.g. [\"report\" \"app.core/render\"]"}}}
    :fn (env-locked tool-export-script)}
   {:name "env_load"
    :description "Load a file, e.g. an edited export, into an environment as one eval_persist."
    :inputSchema {:type "object"
                  :properties {:path {:type "string" :description "Relative to the server's working directory"}
                               :env {:type "string" :description "Default \"default\""}
                               :replace {:type "boolean" :description "Discard an existing environment first (default false)"}
                               :timeout_ms {:type "integer" :description "Default 120000"}}
                  :required ["path"]}
    :fn tool-env-load}
   {:name "about"
    :description "Version, features and built-in library versions of this bb."
    :inputSchema {:type "object" :properties {}}
    :fn tool-about}])

(def tools-by-name (into {} (map (juxt :name identity)) tools))
