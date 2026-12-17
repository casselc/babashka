(ns babashka.mcp.server
  "A Model Context Protocol server for babashka, started by `bb mcp`. It
  speaks JSON-RPC over stdio (the default) or over Streamable HTTP
  (`bb mcp --http [addr]`), and serves the tools in babashka.mcp.tools."
  (:require [babashka.mcp.repl :as repl]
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
  (str "Tools to discover and use what this babashka (bb) binary offers. bb is a"
       " fast-starting native Clojure interpreter for scripting, and it has changed"
       " since your training data, so check here before relying on memory."
       " search is the catch-all; apropos, find_doc, doc, list_namespaces and"
       " ns_publics read the docstrings in the binary; list_classes and doc cover"
       " Java classes (interop works only on classes bb includes); about gives the"
       " version and built-in library versions. eval tries code and discards its"
       " changes, eval_persist keeps them in a named environment, isolated_eval"
       " starts fresh. Each environment logs its eval_persist calls: env_history"
       " shows the log, eject turns it into a runnable script for a human, and"
       " env_load starts an environment from a file.\n\n"
       "Facts: Built in, no dependency needed: JSON (cheshire.core), XML"
       " (clojure.data.xml), YAML (clj-yaml.core, YAML 1.1), CSV (clojure.data.csv),"
       " HTML parsing (Jsoup, org.jsoup.Jsoup), HTML generation (hiccup2.core),"
       " templates (selmer.parser), CLI args (babashka.cli), files (babashka.fs),"
       " processes (babashka.process), HTTP client (babashka.http-client), HTTP"
       " server (org.httpkit.server), C libraries (babashka.ffi), core.async,"
       " tools.build, tools.deps, clojure.test, test.check, spec, timbre,"
       " rewrite-clj. Do not add a built-in library to :deps. Put a script's"
       " dependencies in a bb.edn next to it, or call babashka.deps/add-deps."
       " Databases need libraries such as babashka.sqlite in :deps; JDBC drivers"
       " and clj-http do not work. Exit with a code by throwing"
       " (ex-info msg {:babashka/exit n}), not System/exit. In .cljc files bb takes"
       " the first of the :bb and :clj branches. bb interprets code, so prefer"
       " built-ins that do more per call (frequencies, str/join) over per-element"
       " loops. More: https://github.com/babashka/skills"))

(def all-tools (into tools/tools repl/tools))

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

(defn- call-tool [{:keys [name arguments]}]
  (when-let [{f :fn schema :inputSchema} (some #(when (= name (:name %)) %) (active-tools))]
    (let [args (or arguments {})
          missing (remove #(contains? args (keyword %)) (:required schema))]
      (if (seq missing)
        (text-result (str "Missing required argument(s): " (str/join ", " missing)) true)
        ;; output a tool prints is captured, never sent to the client
        (let [{:keys [value error]} (tools/with-captured-output* #(f args))]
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
                      :instructions (str instructions repl/instructions)}))
        "ping" (result id {})
        "tools/list" (result id {:tools (tool-list)})
        "tools/call" (if-let [r (call-tool params)]
                       (result id r)
                       (error id -32602 (str "Unknown tool: " (:name params))))
        (error id -32601 (str "Method not found: " method)))
      (catch Throwable e
        (error id -32603 (str "Internal error: " (ex-message e)))))))

(defn handle-json
  "The JSON response to a JSON-RPC message or batch, or nil when nothing
  needs an answer."
  [^String s]
  (let [parsed (try (json/parse-string s true) (catch Exception _ ::parse-error))]
    (cond
      (= ::parse-error parsed) (json/generate-string (error nil -32700 "Parse error"))
      (sequential? parsed) (some-> (seq (keep handle parsed)) vec json/generate-string)
      (map? parsed) (some-> (handle parsed) json/generate-string)
      :else (json/generate-string (error nil -32600 "Invalid Request")))))

;;;; stdio

(defn serve-stdio!
  "Reads newline-delimited JSON-RPC from *in* and answers on *out* until
  input ends. Meanwhile System/out points at stderr, so code that writes
  to the process's stdout directly cannot corrupt the protocol stream."
  []
  (let [out *out*
        real-out System/out]
    (System/setOut System/err)
    (try
      (binding [*out* *err*]
        (doseq [line (line-seq (BufferedReader. *in*))
                :when (not (str/blank? line))]
          (when-let [resp (handle-json line)]
            (binding [*out* out]
              (println resp)
              (flush)))))
      (finally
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
  (str "Usage: bb mcp [--http [addr]] [--allow-remote-repl] [--tools names]
              [--disable-tools names]

Starts a Model Context Protocol server that exposes babashka's docs,
namespaces, Java classes and an eval tool to AI agents.

  (no options)   Speak MCP over stdin/stdout.
  --http [addr]  Speak MCP over Streamable HTTP at http://addr/mcp.
                 addr defaults to localhost:1668. The eval tool runs any
                 code it is sent, so only bind beyond localhost on purpose.
  --allow-remote-repl
                 Let repl_connect attach to REPLs on hosts other than
                 localhost.
  --tools a,b    Offer only these tools (comma-separated names).
  --disable-tools c,d
                 Offer every tool but these. Combined with --tools, the
                 disabled ones are taken out of that list.
  --help         Print this help.

Tools: " (str/join ", " tool-names)))

(declare -main)

(defn start!
  "Entry point of `bb mcp`. opts holds :ctx, bb's SCI context that eval
  environments fork from, and :about, a thunk describing this bb."
  [opts args]
  (swap! tools/config merge opts)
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
              (if (:http opts) (serve-http! (:http opts)) (serve-stdio!)))
        "--http" (if (and addr (not (str/starts-with? addr "-")))
                   (recur (drop 2 args) (assoc opts :http addr))
                   (recur (rest args) (assoc opts :http "1668")))
        "--allow-remote-repl" (do (swap! repl/config assoc :allow-remote? true)
                                  (recur (rest args) opts))
        ("--tools" "--disable-tools")
        (recur (drop 2 args) (update opts (keyword (subs opt 2)) (fnil into #{}) (parse-tool-names opt addr)))
        ("--help" "-h") (println usage)
        (binding [*out* *err*]
          (println (str "Unknown option: " opt "\n\n" usage))
          (System/exit 1))))))
