(ns babashka.mcp.server
  "A Model Context Protocol server for babashka, started by `bb mcp`. It
  speaks JSON-RPC over stdio (the default) or over Streamable HTTP
  (`bb mcp --http [addr]`), and serves the tools in babashka.mcp.tools."
  (:require [babashka.mcp.tools :as tools]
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
  (str "Tools to discover and use what this babashka (bb) binary offers, a native"
       " Clojure scripting runtime. search is the catch-all; apropos, find_doc, doc,"
       " list_namespaces and ns_publics read the docstrings shipped in the binary;"
       " list_classes and doc cover Java classes; eval runs Clojure code in a"
       " persistent session so you can try things."))

(defn- tool-list []
  (mapv #(dissoc % :fn) tools/tools))

(defn- text-result [text error?]
  {:content [{:type "text" :text (str text)}] :isError (boolean error?)})

(defn- call-tool [{:keys [name arguments]}]
  (when-let [{f :fn schema :inputSchema} (tools/tools-by-name name)]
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
                      :instructions instructions}))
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
  "Usage: bb mcp [--http [addr]]

Starts a Model Context Protocol server that exposes babashka's docs,
namespaces, Java classes and an eval tool to AI agents.

  (no options)   Speak MCP over stdin/stdout.
  --http [addr]  Speak MCP over Streamable HTTP at http://addr/mcp.
                 addr defaults to localhost:1668. The eval tool runs any
                 code it is sent, so only bind beyond localhost on purpose.
  --help         Print this help.")

(defn -main [& args]
  (let [[opt addr] args]
    (case opt
      nil (serve-stdio!)
      "--http" (serve-http! (or addr "1668"))
      ("--help" "-h") (println usage)
      (binding [*out* *err*]
        (println (str "Unknown option: " opt "\n\n" usage))
        (System/exit 1)))))
