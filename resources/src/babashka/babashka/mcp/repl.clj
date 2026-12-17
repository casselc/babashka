(ns babashka.mcp.repl
  "Tools of `bb mcp` that attach to REPLs running outside the server: any
  nREPL server (bb, JVM Clojure, shadow-cljs...) and prepl servers. Each
  connection has a name, so an agent can keep several open at once and
  evaluate in the process where the work lives."
  (:require [babashka.mcp.progress :as progress]
            [babashka.mcp.repair :as repair]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [nrepl.core :as nrepl])
  (:import [java.util.concurrent LinkedBlockingQueue Semaphore TimeUnit]))

(set! *warn-on-reflection* true)

(def max-output-chars 20000)

(defonce config
  ;; :allow-remote? is set by `bb mcp --allow-remote-repl`
  (atom {:allow-remote? false}))

(defonce ^:private connections (atom {}))

(def ^:private max-connections 16)

(defn- cap
  "s with more appended, keeping at most progress/max-buffer-chars."
  [s more]
  (let [room (- progress/max-buffer-chars (count s))]
    (cond (<= room 0) s
          (<= (count more) room) (str s more)
          :else (str s (subs more 0 room) "\n[more output dropped]"))))

(defn- truncate [s]
  (let [s (str s)]
    (if (> (count s) max-output-chars)
      (str (subs s 0 max-output-chars)
           "\n... [truncated, " (- (count s) max-output-chars) " more chars]")
      s)))

(defn- error [& parts] {:error? true :text (apply str parts)})

(defn- local-host? [host]
  (boolean (or (#{"localhost" "::1" "[::1]"} (str/lower-case host))
               (re-matches #"127(\.\d{1,3}){3}" host))))

(defn- call-with-timeout
  "Calls f on another thread; its value, or ::timeout after ms."
  [ms f]
  (let [fut (future (f))
        res (deref fut ms ::timeout)]
    (when (= ::timeout res) (future-cancel fut))
    res))

(defn- read-port-file [path]
  (let [f (io/file path)]
    (when (.isFile f)
      (try (Integer/parseInt (str/trim (slurp f)))
           (catch NumberFormatException _
             (throw (ex-info (str path " does not hold a port number.") {})))))))

(def ^:private default-port-files
  [".nrepl-port" ".shadow-cljs/nrepl.port"])

(defn- resolve-port
  "The port to connect to: port, else the number in port_file, else for
  nREPL the first port file found in the server's working directory."
  [{:keys [port port_file]} kind]
  (cond
    port (long port)
    port_file (or (read-port-file port_file)
                  (throw (ex-info (str "No port file " port_file " (relative paths start at "
                                       (System/getProperty "user.dir") ").") {})))
    (= "nrepl" kind) (or (some read-port-file default-port-files)
                         (throw (ex-info (str "No port given and no " (str/join " or " default-port-files)
                                              " in " (System/getProperty "user.dir")
                                              ". Pass port or port_file.") {})))
    :else (throw (ex-info "A prepl connection needs port or port_file." {}))))

;;;; nREPL

(defn- connect-nrepl [{:keys [host port socket]}]
  (let [transport (if socket
                    (nrepl/connect :socket socket)
                    (nrepl/connect :host host :port port))]
    (try
      (let [client (nrepl/client transport Long/MAX_VALUE)
            ;; describe proves the other side speaks nREPL; a plain socket REPL never answers
            info (call-with-timeout 10000 #(nrepl/combine-responses
                                            (nrepl/message client {:op "describe"})))
            _ (when (= ::timeout info)
                (throw (ex-info "No nREPL answer within 10 s. Is this an nREPL port? For a prepl, pass kind \"prepl\"." {})))
            session (nrepl/client-session client)
            versions (into (sorted-map)
                           (keep (fn [[k v]] (when-let [s (:version-string v)] [(name k) s])))
                           (:versions info))]
        {:kind "nrepl"
         :transport transport
         :session session
         :versions versions
         :ops (set (map name (keys (:ops info))))
         :ns (atom "user")})
      (catch Throwable e
        (.close ^java.io.Closeable transport)
        (throw e)))))

(defn- nrepl-eval
  "Evaluates code over an nREPL connection. Returns {:values :out :err
  :ex :ns :status :timed-out?}."
  [{:keys [session] :as conn} code ns timeout]
  (let [id (str (java.util.UUID/randomUUID))
        acc (atom {:values [] :out "" :err ""})
        msg (cond-> {:op "eval" :code code :id id}
              ns (assoc :ns ns))
        work (future
               (doseq [{:keys [value out err ex root-ex status] :as r} (nrepl/message session msg)]
                 (when (:ns r) (reset! (:ns conn) (:ns r)))
                 (swap! acc (fn [a]
                              (cond-> a
                                value (update :values conj value)
                                out (update :out cap out)
                                err (update :err cap err)
                                ex (assoc :ex (str/replace-first ex #"^class " "")
                                          :root-ex (some-> root-ex (str/replace-first #"^class " "")))
                                status (update :status (fnil into #{}) status))))
                 ;; the code read *in*: answer with end of input instead of hanging
                 (when (some #{"need-input"} status)
                   (doall (nrepl/message session {:op "stdin" :stdin ""}))))
               ::done)]
    (if (= ::done (let [start (System/currentTimeMillis)
                        seen (atom [0 0])]
                    ;; report new output each interval while waiting
                    (loop []
                      (let [left (- (+ start timeout) (System/currentTimeMillis))
                            r (deref work (max 0 (min left progress/interval-ms)) ::pending)]
                        (cond
                          (not= ::pending r) r
                          (<= left progress/interval-ms) ::timeout
                          :else
                          (let [{:keys [out err]} @acc
                                [so se] @seen
                                elapsed (- (System/currentTimeMillis) start)]
                            (reset! seen [(count out) (count err)])
                            (progress/report!
                             elapsed
                             (str "running " elapsed " ms"
                                  (when (> (count out) so) (str "\n" (subs out so)))
                                  (when (> (count err) se) (str "\n[stderr] " (subs err se)))))
                            (recur)))))))
      @acc
      (do
        (doall (nrepl/message session {:op "interrupt" :interrupt-id id}))
        ;; give the interrupted eval a moment to report what it got to
        (deref work 2000 nil)
        (assoc @acc :timed-out? true)))))

;;;; prepl

(defn- prepl-reader
  "Reads prepl messages off in onto q until the stream ends, then puts ::closed."
  [^java.io.Reader in ^LinkedBlockingQueue q]
  (future
    (let [r (java.io.PushbackReader. in)]
      (try
        (loop []
          (let [m (edn/read {:eof ::eof :default tagged-literal} r)]
            (when-not (= ::eof m)
              ;; output nobody collects (between evals) is dropped once the queue is full
              (.offer q m)
              (recur))))
        (catch Throwable _ nil)
        ;; make room for the end marker if the queue is full
        (finally (when-not (.offer q ::closed) (.clear q) (.put q ::closed)))))))

(defn- prepl-send! [{:keys [^java.io.Writer writer]} ^String s]
  (.write writer s)
  (.write writer "\n")
  (.flush writer))

(defn- prepl-collect
  "Takes prepl messages until the :ret of sentinel, the stream's end or the
  deadline, reporting progress meanwhile. Returns {:msgs :end}, :end being
  :sentinel, :closed or :timeout."
  [^LinkedBlockingQueue q sentinel deadline]
  (let [out-chars (volatile! 0)]
  (loop [msgs [] reported 0 last-report (System/currentTimeMillis) started (System/currentTimeMillis)]
    (let [t (System/currentTimeMillis)
          left (- deadline t)
          m (when (pos? left) (.poll q (min left progress/interval-ms) TimeUnit/MILLISECONDS))]
      (cond
        (and (nil? m) (pos? (- deadline (System/currentTimeMillis))))
        (if (>= (- (System/currentTimeMillis) last-report) progress/interval-ms)
          (do (progress/report!
               (- (System/currentTimeMillis) started)
               (str "running " (- (System/currentTimeMillis) started) " ms"
                    (let [new (drop reported msgs)
                          text (apply str (keep #(when (#{:out :err} (:tag %)) (:val %)) new))]
                      (when (seq text) (str "\n" text)))))
              (recur msgs (count msgs) (System/currentTimeMillis) started))
          (recur msgs reported last-report started))
        (nil? m) {:msgs msgs :end :timeout}
        (= ::closed m) {:msgs msgs :end :closed}
        (and (= :ret (:tag m)) (= (pr-str sentinel) (:val m))) {:msgs msgs :end :sentinel :ns (:ns m)}
        ;; past the output budget, keep only messages that aren't output
        (and (#{:out :err} (:tag m))
             (> (vswap! out-chars + (count (str (:val m)))) progress/max-buffer-chars))
        (recur msgs reported last-report started)
        :else (recur (conj msgs m) reported last-report started))))))

(defn- sentinel [] (keyword "babashka.mcp.repl" (str "done-" (java.util.UUID/randomUUID))))

(defn- connect-prepl [{:keys [host port]}]
  (let [sock (doto (java.net.Socket.)
               (.connect (java.net.InetSocketAddress. ^String host (int port)) 5000))
        q (LinkedBlockingQueue. 10000)
        conn {:kind "prepl"
              :sock sock
              :writer (io/writer (.getOutputStream sock))
              :queue q
              :ns (atom "user")}]
    (prepl-reader (io/reader (.getInputStream sock)) q)
    (let [s (sentinel)]
      (prepl-send! conn (pr-str s))
      (let [{:keys [end ns]} (prepl-collect q s (+ (System/currentTimeMillis) 10000))]
        (when-not (= :sentinel end)
          (.close sock)
          (throw (ex-info (str "No prepl answer within 10 s. Is this a prepl port?"
                               " An nREPL port needs kind \"nrepl\"; a plain socket REPL is not supported.") {})))
        (when ns (reset! (:ns conn) ns))
        conn))))

(defn- exception-summary
  "The cause and type of a Throwable->map that prepl printed as a string."
  [s]
  (try
    (let [{:keys [via cause]} (edn/read-string {:default tagged-literal} s)]
      (str (some-> via last :type) ": " cause))
    (catch Exception _ (truncate s))))

(defn- prepl-eval [{:keys [queue ^java.net.Socket sock] :as conn} code ns timeout]
  (let [s (sentinel)
        ;; drop leftovers (taps, output of earlier timed-out work)
        stale (let [l (java.util.ArrayList.)] (.drainTo ^LinkedBlockingQueue queue l) (vec l))
        closed? (some #{::closed} stale)]
    (if closed?
      {:closed? true :values [] :out "" :err ""}
      (do
        (prepl-send! conn (str (when ns (str "(in-ns '" ns ")\n")) code "\n" (pr-str s)))
        (let [{:keys [msgs end] :as r} (prepl-collect queue s (+ (System/currentTimeMillis) timeout))
              msgs (cond->> msgs ns rest)
              ret-ex (first (filter #(and (= :ret (:tag %)) (:exception %)) msgs))]
          (when (:ns r) (reset! (:ns conn) (:ns r)))
          (when (= :timeout end)
            ;; prepl has no interrupt: close, so the remote side stops reading
            (.close sock))
          {:values (vec (keep #(when (and (= :ret (:tag %)) (not (:exception %))) (:val %)) msgs))
           :out (apply str (keep #(when (= :out (:tag %)) (:val %)) msgs))
           :err (apply str (keep #(when (= :err (:tag %)) (:val %)) msgs))
           :taps (vec (keep #(when (= :tap (:tag %)) (:val %)) msgs))
           :ex (some-> ret-ex :val exception-summary)
           :timed-out? (= :timeout end)
           :closed? (= :closed end)})))))

;;;; tools

(defn- address [{:keys [host port socket]}]
  (if socket (str "unix://" socket) (str host ":" port)))

(defn- describe-conn [conn-name {:keys [kind versions] :as c}]
  (str conn-name ": " kind " at " (address c) ", ns " @(:ns c)
       (when (seq versions)
         (str ", " (str/join ", " (map (fn [[k v]] (str k " " v)) versions))))))

(defn tool-repl-connect [{:keys [name kind host port port_file socket] :as args}]
  (let [conn-name (or name "default")
        kind (str/lower-case (or kind "nrepl"))
        host (or host "127.0.0.1")]
    (cond
      (>= (count @connections) max-connections)
      (error "Already " max-connections " REPL connections open: repl_disconnect one first.")

      (contains? @connections conn-name)
      (error "A connection named " conn-name " is open: "
             (describe-conn conn-name (@connections conn-name))
             ". Pick another name, or repl_disconnect it first.")

      (not (#{"nrepl" "prepl"} kind))
      (error "kind must be \"nrepl\" or \"prepl\". Plain socket REPLs are not supported:"
             " start a prepl (clojure.core.server/io-prepl) instead.")

      (and socket (not= "nrepl" kind))
      (error "socket (a Unix domain socket) works only with kind \"nrepl\".")

      (and (not socket) (not (local-host? host)) (not (:allow-remote? @config)))
      (error "Refused to connect to " host ": only localhost is allowed. Start the server"
             " with bb mcp --allow-remote-repl to allow other hosts.")

      :else
      (try
        (let [target (if socket
                       {:socket socket}
                       {:host host :port (resolve-port args kind)})
              conn (merge target
                          (if (= "nrepl" kind) (connect-nrepl target) (connect-prepl target))
                          {:lock (Semaphore. 1)})]
          (swap! connections assoc conn-name conn)
          (str "Connected. " (describe-conn conn-name conn)
               "\nUse repl_eval with name " (pr-str conn-name) "."))
        (catch java.net.ConnectException e
          (error "Could not connect to " (address (assoc args :host host :port (or port "?"))) ": " (ex-message e)))
        (catch Exception e
          (error (or (ex-message e) (str (class e)))))))))

(defn- format-eval [conn-name conn {:keys [values out err taps ex root-ex status timed-out? closed?]} ms timeout]
  (let [err? (boolean (or ex timed-out? closed? (some #{"eval-error"} status)))]
    {:error? err?
     :text (truncate
            (str (when (seq out) (str "--- stdout ---\n" out (when-not (str/ends-with? out "\n") "\n")))
                 (when (seq err) (str "--- stderr ---\n" err (when-not (str/ends-with? err "\n") "\n")))
                 (when (seq taps) (str "--- tap> ---\n" (str/join "\n" taps) "\n"))
                 (cond
                   (seq values) (str (if (= 1 (count values)) "--- value ---\n" "--- values ---\n")
                                     (str/join "\n" values) "\n")
                   :else nil)
                 (when ex (str "--- exception ---\n" ex
                               (when (and root-ex (not= root-ex ex)) (str " (root cause " root-ex ")"))
                               "\n"))
                 (when timed-out?
                   (str "--- timed out after " timeout " ms ---\n"
                        (if (= "nrepl" (:kind conn))
                          "Sent an nREPL interrupt. Some servers cannot stop every evaluation, so check before relying on its result.\n"
                          "prepl cannot interrupt, so the connection was closed. repl_disconnect and repl_connect again.\n")))
                 (when (and closed? (not timed-out?))
                   "--- connection closed ---\nThe REPL ended the connection, or an earlier timeout closed it. repl_disconnect and repl_connect again.\n")
                 "--- repl " conn-name " (" (:kind conn) " at " (address conn) "), ns " @(:ns conn)
                 ", " ms " ms ---"))}))

(defn tool-repl-eval [{:keys [name code ns timeout_ms]}]
  (let [conn-name (or name "default")
        timeout (long (or timeout_ms 30000))]
    (if-let [{:keys [kind ^Semaphore lock] :as conn} (@connections conn-name)]
      (if-let [fix (repair/repair code)]
        ;; this is someone's live process: let the agent decide to run the fix
        (error "Not run: the code has unbalanced delimiters (" (:error fix) ")."
               " Reading the indentation as intended gives the code below;"
               " send it with repl_eval if that is what you meant.\n" (:code fix))
      ;; once it holds the connection, later requests may run alongside
      (if-not (when (.tryAcquire lock timeout TimeUnit/MILLISECONDS) (progress/release!) true)
        (error "Connection " conn-name " is still busy with another evaluation after " timeout " ms.")
        (try
          (let [start (System/currentTimeMillis)
                res (if (= "nrepl" kind)
                      (nrepl-eval conn code ns timeout)
                      (prepl-eval conn code ns timeout))]
            (format-eval conn-name conn res (- (System/currentTimeMillis) start) timeout))
          (catch java.net.SocketException e
            (error "The connection to " conn-name " failed: " (ex-message e)
                   ". repl_disconnect and repl_connect again."))
          (finally (.release lock)))))
      (error "No connection named " conn-name "."
             (if (seq @connections)
               (str " Open: " (str/join ", " (sort (keys @connections))) ".")
               " Open one with repl_connect.")))))

(defn tool-repl-list [_]
  (let [cs @connections]
    (if (seq cs)
      (str/join "\n" (for [[n c] (sort-by key cs)] (describe-conn n c)))
      "No REPL connections. Open one with repl_connect.")))

(defn- close! [{:keys [kind session transport ^java.net.Socket sock]}]
  (try
    (if (= "nrepl" kind)
      (try (call-with-timeout 2000 #(doall (session {:op "close"})))
           (finally (.close ^java.io.Closeable transport)))
      (.close sock))
    (catch Exception _ nil)))

(defn close-all!
  "Closes every connection, as the server shuts down."
  []
  (let [[old _] (swap-vals! connections empty)]
    (run! close! (vals old))))

(defn tool-repl-disconnect [{:keys [name]}]
  (let [conn-name (or name "default")
        [old _] (swap-vals! connections dissoc conn-name)]
    (if-let [c (old conn-name)]
      (do (close! c)
          (str "Disconnected " conn-name "."))
      (error "No connection named " conn-name "."))))

(def tools
  [{:name "repl_connect"
    :description "Connect by name to a running nREPL (bb, Clojure, shadow-cljs...) or prepl. Without port, reads .nrepl-port or .shadow-cljs/nrepl.port. Localhost only unless bb mcp has --allow-remote-repl."
    :inputSchema {:type "object"
                  :properties {:name {:type "string" :description "Default \"default\""}
                               :kind {:type "string" :enum ["nrepl" "prepl"]}
                               :host {:type "string" :description "Default 127.0.0.1"}
                               :port {:type "integer"}
                               :port_file {:type "string" :description "e.g. .nrepl-port"}
                               :socket {:type "string" :description "Unix socket path (nREPL), instead of host and port"}}}
    :fn tool-repl-connect}
   {:name "repl_eval"
    :description "Evaluate code in a connected REPL's process. Returns values, stdout, stderr and exception. On timeout nREPL is interrupted; prepl is disconnected."
    :inputSchema {:type "object"
                  :properties {:code {:type "string" :description "Forms"}
                               :name {:type "string" :description "Default \"default\""}
                               :ns {:type "string" :description "Default: the connection's current namespace"}
                               :timeout_ms {:type "integer" :description "Default 30000"}}
                  :required ["code"]}
    :fn tool-repl-eval}
   {:name "repl_list"
    :description "Open REPL connections."
    :inputSchema {:type "object" :properties {}}
    :fn tool-repl-list}
   {:name "repl_disconnect"
    :description "Close a REPL connection."
    :inputSchema {:type "object"
                  :properties {:name {:type "string" :description "Default \"default\""}}}
    :fn tool-repl-disconnect}])
