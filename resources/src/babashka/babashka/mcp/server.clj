(ns babashka.mcp.server
  "A Model Context Protocol server for babashka, started by `bb mcp`. It
  speaks JSON-RPC over stdio (the default) or over Streamable HTTP
  (`bb mcp --http [addr]`), and serves the tools in babashka.mcp.tools."
  (:require [babashka.mcp.progress :as progress]
            [babashka.mcp.repair :as repair]
            [babashka.mcp.repl :as repl]
            [babashka.mcp.script :as script]
            [babashka.mcp.tools :as tools]
            [cheshire.core :as json]
            [clojure.string :as str])
  (:import [java.io BufferedReader]))

(set! *warn-on-reflection* true)

(def supported-versions
  "Protocol versions this server speaks, newest first."
  ["2025-11-25" "2025-06-18" "2025-03-26" "2024-11-05"])

(defn- bb-version []
  (or (System/getProperty "babashka.version") "unknown"))

(def instructions
  (str "babashka (bb) is a fast-starting native Clojure interpreter that changes"
       " faster than your training data, so check here before relying on memory."
       " Start with search; eval to try code. Evals fix unbalanced delimiters"
       " from the indentation and show what they ran.\n\n"
       "Building a script: use a clean environment, as exports include stale"
       " experiments. env_load {env: \"hn\", path: \"report.clj\"} to start"
       " from a file; eval_persist {env: \"hn\"} the defns, e.g. (defn main [& args]"
       " ...), redefining only what changes; test"
       " with eval {env: \"hn\"}; preview export_script {env: \"hn\", main:"
       " \"main\"} (its manifest shows what runs at load); add path to write;"
       " check with run_script. Environments run in parallel, one eval each, and"
       " end with the server; list_envs shows their saved logs.\n\n"
       "Built in, never add to :deps: JSON cheshire.core, XML clojure.data.xml,"
       " YAML clj-yaml.core (YAML 1.1), CSV clojure.data.csv, HTML parsing"
       " org.jsoup.Jsoup, HTML generation hiccup2.core, templates selmer.parser,"
       " CLI babashka.cli, files babashka.fs, processes babashka.process, HTTP"
       " babashka.http-client and org.httpkit.server, C libraries babashka.ffi,"
       " core.async, tools.build, tools.deps, clojure.test, test.check, spec,"
       " timbre, rewrite-clj. Other dependencies go in bb.edn :deps or"
       " babashka.deps/add-deps. JDBC and clj-http don't work; for databases use"
       " babashka.sqlite and similar. Exit with (throw (ex-info msg"
       " {:babashka/exit n})), not System/exit. In .cljc, bb takes the first of"
       " :bb and :clj. bb interprets code, so prefer built-ins that do more per"
       " call over per-element loops. More: https://github.com/babashka/skills"))

(def all-tools (-> tools/tools (into script/tools) (into repl/tools)))

(def ^:private tool-names (mapv :name all-tools))

(defonce ^{:private true
           :doc "Names of the tools this server offers, set by --tools and
  --disable-tools; nil means all of them."}
  enabled-tools
  (atom nil))

(defn- active-tools []
  (if-let [enabled @enabled-tools]
    (filterv #(enabled (:name %)) all-tools)
    all-tools))

(defn- tool-list []
  (mapv #(dissoc % :fn) (active-tools)))

(defn- text-result [text error?]
  {:content [{:type "text" :text (str text)}] :isError (boolean error?)})

;; sends a JSON-RPC notification to the client while a request is being
;; handled; set by serve-stdio! (Streamable HTTP answers with one JSON body)
(defonce ^:private notify (atom nil))

(defn- progress-fn [token]
  (when-let [send! (and (some? token) @notify)]
    (fn [p message]
      (send! {:jsonrpc "2.0" :method "notifications/progress"
              :params {:progressToken token :progress p :message message}}))))

(defn- call-tool [{:keys [name arguments] :as params}]
  (when-let [{f :fn schema :inputSchema} (some #(when (= name (:name %)) %) (active-tools))]
    (let [args (or arguments {})
          missing (remove #(contains? args (keyword %)) (:required schema))]
      (if (seq missing)
        (text-result (str "Missing required argument(s): " (str/join ", " missing)) true)
        ;; output a tool prints is captured, never sent to the client
        (let [{:keys [value error]} (binding [progress/*report* (progress-fn (get-in params [:_meta :progressToken]))]
                                      (tools/with-captured-output* #(f args)))]
          (cond
            error (text-result (str "Error: " (.getName (class error)) ": " (ex-message error)) true)
            (map? value) (text-result (:text value) (:error? value))
            :else (text-result (tools/truncate value) false)))))))

(defn- result [id r] {:jsonrpc "2.0" :id id :result r})

(defn- error [id code message]
  {:jsonrpc "2.0" :id id :error {:code code :message message}})

(defn handle
  "The response to one JSON-RPC message (a map with keyword keys), or nil
  for a notification."
  [{:keys [id method params] :as msg}]
  (cond
    (not (string? method))
    (when (contains? msg :id) (error id -32600 "Invalid Request"))

    ;; notifications need no answer
    (not (contains? msg :id)) nil

    :else
    (try
      (case method
        "initialize"
        (let [requested (:protocolVersion params)]
          (result id {:protocolVersion (if (some #{requested} supported-versions)
                                         requested
                                         (first supported-versions))
                      :capabilities {:tools {:listChanged false}}
                      :serverInfo {:name "babashka" :version (bb-version)}
                      :instructions instructions}))
        "ping" (result id {})
        "tools/list" (result id {:tools (tool-list)})
        "tools/call" (if-let [r (call-tool params)]
                       (result id r)
                       (error id -32602 (str "Unknown tool: " (:name params))))
        (error id -32601 (str "Method not found: " method)))
      (catch Throwable e
        (error id -32603 (str "Internal error: " (ex-message e)))))))

(defn- register-call!
  "Registers a tools/call request in tools/calls, so list_envs shows it and
  the client can cancel it, before it runs."
  [{:keys [id params]}]
  (let [what (tools/call-label (:name params) (:arguments params))]
    (swap! tools/calls assoc id {:what what :started (System/currentTimeMillis) :job (atom {})})
    (tools/log! "request " id ": " what " started")))

(defn- tracked-call
  "Handles a registered tools/call request, logging how it ended."
  [{:keys [id] :as msg}]
  (let [{:keys [what started job]} (get @tools/calls id)]
    (try
      (let [resp (binding [tools/*job* job] (handle msg))]
        (tools/log! "request " id ": " what " finished in "
                    (- (System/currentTimeMillis) started) " ms"
                    (cond (:error resp) " (protocol error)"
                          (get-in resp [:result :isError]) " (error result)"))
        resp)
      (finally (swap! tools/calls dissoc id)))))

(defn- cancel-request!
  "Handles notifications/cancelled: stops the request if it still runs."
  [{:keys [requestId reason]}]
  (when-let [{:keys [what job]} (get @tools/calls requestId)]
    (tools/log! "request " requestId ": " what " cancelled by the client"
                (when reason (str " (" reason ")")))
    (tools/cancel! job)))

(defn handle-json
  "The JSON response to a JSON-RPC message or batch, or nil when nothing
  needs an answer."
  [^String s]
  (let [parsed (try (json/parse-string s true) (catch Exception _ ::parse-error))]
    (cond
      (= ::parse-error parsed) (json/generate-string (error nil -32700 "Parse error"))
      (sequential? parsed) (some-> (seq (keep handle parsed)) vec json/generate-string)
      (and (map? parsed) (= "tools/call" (:method parsed)) (contains? parsed :id))
      (do (register-call! parsed)
          (json/generate-string (tracked-call parsed)))
      (map? parsed) (some-> (handle parsed) json/generate-string)
      :else (json/generate-string (error nil -32600 "Invalid Request")))))

;;;; stdio

(defn serve-stdio!
  "Reads newline-delimited JSON-RPC from *in* and answers on *out* until
  input ends. Meanwhile System/out points at stderr, so code that writes
  to the process's stdout directly cannot corrupt the protocol stream."
  []
  (let [out *out*
        real-out System/out
        lock (Object.)
        write! (fn [s] (locking lock
                         (binding [*out* out]
                           (println s)
                           (flush))))]
    (System/setOut System/err)
    (reset! notify (fn [msg] (write! (json/generate-string msg))))
    ;; a watchdog: calls running long are logged every minute
    (future
      (loop []
        (Thread/sleep 60000)
        (doseq [[id {:keys [what started job]}] @tools/calls
                :let [ms (- (System/currentTimeMillis) started)]
                :when (> ms 60000)]
          (tools/log! "request " id ": " what " still running after " ms " ms"
                      (some->> (some-> job deref :form-at (#(%))) (str ", in the form at "))))
        (recur)))
    (try
      (binding [*out* *err*]
        ;; Each tools/call runs on its own thread, so a long evaluation never
        ;; holds up list_envs, eval_status, eval_cancel or a cancel
        ;; notification behind it.
        (doseq [line (line-seq (BufferedReader. *in*))
                :when (not (str/blank? line))]
          (let [msg (try (json/parse-string line true) (catch Exception _ nil))]
            (cond
              (and (map? msg) (= "tools/call" (:method msg)) (contains? msg :id))
              (let [started (promise)]
                (register-call! msg)
                (future
                  (binding [progress/*started* started]
                    (write! (json/generate-string
                             (try (tracked-call msg)
                                  (catch Throwable e
                                    (error (:id msg) -32603 (str "Internal error: " (ex-message e)))))))
                    (deliver started true)))
                ;; keep requests in order: go on once this one finished or can no
                ;; longer be overtaken (it holds its env's lock, say), or after 5 s
                (when (= ::waiting (deref started 5000 ::waiting))
                  (tools/log! "request " (:id msg) " is still running after 5 s;"
                              " reading the next request")))

              (and (map? msg) (= "notifications/cancelled" (:method msg)))
              (cancel-request! (:params msg))

              :else
              (when-let [resp (handle-json line)]
                (write! resp))))))
      ;; input ended: let calls still running answer, up to a minute
      (let [until (+ (System/currentTimeMillis) 60000)]
        (while (and (seq @tools/calls) (< (System/currentTimeMillis) until))
          (Thread/sleep 50)))
      (finally
        (reset! notify nil)
        (System/setOut real-out)))))

;;;; Streamable HTTP

(defn- parse-address [addr]
  (let [addr (str addr)
        [host port] (if (str/includes? addr ":")
                      (let [i (str/last-index-of addr ":")]
                        [(subs addr 0 i) (subs addr (inc i))])
                      ["localhost" addr])]
    {:host (if (str/blank? host) "localhost" host)
     :port (Integer/parseInt port)}))

(defn- local-origin? [origin]
  (or (nil? origin)
      (boolean (re-matches #"(?i)https?://(localhost|127\.0\.0\.1|\[::1\])(:\d+)?/?" origin))))

(defn- http-handler [req]
  (let [origin (get-in req [:headers "origin"])]
    (cond
      (not= "/mcp" (:uri req))
      {:status 404 :body "Not found. The MCP endpoint is /mcp."}

      (not (local-origin? origin))
      {:status 403 :body "Forbidden origin"}

      (= :post (:request-method req))
      (if-let [resp (handle-json (slurp (:body req)))]
        {:status 200 :headers {"Content-Type" "application/json"} :body resp}
        {:status 202})

      ;; no server-initiated messages, so no SSE stream
      :else {:status 405 :headers {"Allow" "POST"}})))

(defn serve-http!
  "Serves MCP over Streamable HTTP at http://addr/mcp and blocks. Each POST
  gets a plain JSON answer; there are no sessions or SSE streams."
  [addr]
  (require 'org.httpkit.server)
  (let [{:keys [host port]} (parse-address addr)
        run-server (resolve 'org.httpkit.server/run-server)]
    (run-server http-handler {:ip host :port port})
    (binding [*out* *err*]
      (println (str "Babashka MCP server listening on http://" host ":" port "/mcp")))
    @(promise)))

(def ^:private usage
  (str "Usage: bb mcp [--http [addr]] [--allow-remote-repl] [--no-repair]
              [--no-hints] [--tools names] [--disable-tools names]

Starts a Model Context Protocol server that exposes babashka's docs,
namespaces, Java classes and an eval tool to AI agents.

  (no options)   Speak MCP over stdin/stdout.
  --http [addr]  Speak MCP over Streamable HTTP at http://addr/mcp.
                 addr defaults to localhost:1668. The eval tool runs any
                 code it is sent, so only bind beyond localhost on purpose.
  --allow-remote-repl
                 Let repl_connect attach to REPLs on hosts other than
                 localhost.
  --no-repair    Report code with unbalanced delimiters as a read error
                 instead of repairing it from its indentation.
  --no-hints     Leave out the one-time tips some results end with.
  --tools a,b    Offer only these tools (comma-separated names).
  --disable-tools c,d
                 Offer every tool but these. Combined with --tools, the
                 disabled ones are taken out of that list.
  --help         Print this help.

Each tool call is logged to stderr and to server.log under
<tmp>/bb-mcp/<session>/; list_envs shows that path and the calls running.

Tools: " (str/join ", " tool-names)))

(declare -main)

(defn start!
  "Entry point of `bb mcp`. opts holds :ctx, bb's SCI context that eval
  environments fork from, and :about, a thunk describing this bb."
  [opts args]
  (swap! tools/config merge opts)
  (swap! script/config assoc :bb-path (:bb-path opts))
  (apply -main args))

(defn- parse-tool-names
  "The set of tool names in a comma-separated list. Exits with a message
  when one is unknown."
  [opt s]
  (let [names (into #{} (comp (map str/trim) (remove str/blank?))
                    (str/split (str s) #","))
        unknown (remove (set tool-names) (sort names))]
    (when (or (empty? names) (seq unknown))
      (binding [*out* *err*]
        (println (str (if (seq unknown)
                        (str "Unknown tool(s) for " opt ": " (str/join ", " unknown))
                        (str opt " needs a comma-separated list of tool names"))
                      "\nTools: " (str/join ", " tool-names)))
        (System/exit 1)))
    names))

(defn -main [& args]
  (loop [args args opts {}]
    (let [[opt addr] args]
      (case opt
        nil (do
              (when (or (:tools opts) (:disable-tools opts))
                (reset! enabled-tools
                        (reduce disj (or (:tools opts) (set tool-names)) (:disable-tools opts))))
              (.addShutdownHook (Runtime/getRuntime)
                                (Thread. (fn []
                                           (script/kill-all!)
                                           (repl/close-all!)
                                           (tools/shutdown!))))
              (future (tools/maybe-prune!))
              (if (:http opts) (serve-http! (:http opts)) (serve-stdio!)))
        "--http" (if (and addr (not (str/starts-with? addr "-")))
                   (recur (drop 2 args) (assoc opts :http addr))
                   (recur (rest args) (assoc opts :http "1668")))
        "--no-repair" (do (reset! repair/enabled? false)
                          (recur (rest args) opts))
        "--no-hints" (do (reset! tools/hints? false)
                         (recur (rest args) opts))
        "--allow-remote-repl" (do (swap! repl/config assoc :allow-remote? true)
                                  (recur (rest args) opts))
        ("--tools" "--disable-tools")
        (recur (drop 2 args) (update opts (keyword (subs opt 2)) (fnil into #{}) (parse-tool-names opt addr)))
        ("--help" "-h") (println usage)
        (binding [*out* *err*]
          (println (str "Unknown option: " opt "\n\n" usage))
          (System/exit 1))))))
