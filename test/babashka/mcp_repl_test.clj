(ns babashka.mcp-repl-test
  "The repl_* tools of `bb mcp`, against bb's own nREPL and prepl servers."
  (:require
   [babashka.fs :as fs]
   [babashka.process :as p]
   [babashka.test-utils :as tu]
   [babashka.wait :as wait]
   [cheshire.core :as json]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]))

(def nrepl-port 1693)
(def prepl-port 1694)

(defn- mcp [& msgs]
  (let [out (tu/bb (str/join "\n" (map json/generate-string msgs)) "mcp")]
    (into {}
          (comp (remove str/blank?)
                (map #(json/parse-string % true))
                (map (juxt :id identity)))
          (str/split-lines out))))

(defn- call [id tool args]
  {:jsonrpc "2.0" :id id :method "tools/call" :params {:name tool :arguments args}})

(defn- text [resp] (-> resp :result :content first :text))
(defn- error? [resp] (-> resp :result :isError))

(defn- with-repl-servers
  "Starts an nREPL and a prepl server in bb, then calls f. In-process on
  the JVM (where they stay up until the JVM exits), a process natively."
  [f]
  (let [script (str "(babashka.nrepl.server/start-server! {:host \"127.0.0.1\" :port " nrepl-port " :quiet true})\n"
                    "(clojure.core.server/start-server {:name \"mcp-test-prepl\" :port " prepl-port
                    " :accept 'clojure.core.server/io-prepl})\n"
                    (when-not tu/jvm? "@(promise)\n"))
        file (str (fs/create-temp-file {:suffix ".clj"}))
        proc (atom nil)]
    (spit file script)
    (try
      (if tu/jvm?
        (tu/bb nil file)
        (reset! proc (p/process ["./bb" file] {:err :inherit})))
      (wait/wait-for-port "127.0.0.1" nrepl-port {:timeout 10000})
      (wait/wait-for-port "127.0.0.1" prepl-port {:timeout 10000})
      (f)
      (finally
        (some-> @proc p/destroy-tree)
        (fs/delete-if-exists file)))))

(deftest ^:skip-windows mcp-repl-test
  (with-repl-servers
    (fn []
      (let [port-file (str (fs/create-temp-file {:suffix ".port"}))
            _ (spit port-file (str nrepl-port "\n"))
            rs (mcp {:jsonrpc "2.0" :id 1 :method "initialize"
                     :params {:protocolVersion "2025-06-18" :capabilities {}
                              :clientInfo {:name "test" :version "0"}}}
                    {:jsonrpc "2.0" :id 2 :method "tools/list"}
                    (call 3 "repl_connect" {:name "n" :port nrepl-port})
                    (call 4 "repl_connect" {:name "p" :kind "prepl" :port prepl-port})
                    (call 5 "repl_connect" {:name "far" :host "example.com" :port 1})
                    (call 6 "repl_eval" {:name "n" :code "(println :out) (def z 41) (inc z)"})
                    (call 7 "repl_eval" {:name "n" :code "(inc z)"})
                    (call 8 "repl_eval" {:name "n" :code "(/ 1 0)"})
                    (call 9 "repl_eval" {:name "n" :code "(Thread/sleep 20000)" :timeout_ms 1000})
                    (call 10 "repl_eval" {:name "n" :code "(+ 1 2)"})
                    (call 11 "repl_eval" {:name "p" :code "(println :pout) (def q 1) (+ q 2)"})
                    (call 12 "repl_eval" {:name "p" :code "(/ 1 0)"})
                    (call 13 "repl_eval" {:name "p" :code "(str *ns*)" :ns "clojure.string"})
                    (call 14 "repl_list" {})
                    (call 15 "repl_disconnect" {:name "p"})
                    (call 16 "repl_eval" {:name "p" :code "1"})
                    (call 17 "repl_connect" {:name "f" :port_file port-file})
                    (call 18 "repl_eval" {:name "f" :code "(inc 1)"})
                    (call 19 "repl_connect" {:name "n" :port nrepl-port})
                    (call 20 "repl_eval" {:name "f" :code "(let [x 1]\n  (inc x"}))]
        (fs/delete-if-exists port-file)
        (testing "the tools are listed and described"
          (is (every? (set (map :name (-> (rs 2) :result :tools)))
                      ["repl_connect" "repl_eval" "repl_list" "repl_disconnect"]))
          (is (str/includes? (-> (rs 1) :result :instructions) "babashka")))
        (testing "connect to nREPL and prepl, refuse other hosts"
          (is (str/includes? (text (rs 3)) "Connected. n: nrepl"))
          (is (str/includes? (text (rs 4)) "Connected. p: prepl"))
          (is (error? (rs 5)))
          (is (str/includes? (text (rs 5)) "--allow-remote-repl")))
        (testing "nREPL eval returns output and values, and keeps state"
          (is (str/includes? (text (rs 6)) ":out"))
          (is (str/includes? (text (rs 6)) "42"))
          (is (not (error? (rs 6))))
          (is (str/includes? (text (rs 7)) "42")))
        (testing "nREPL errors and timeouts"
          (is (error? (rs 8)))
          (is (str/includes? (text (rs 8)) "ArithmeticException"))
          (is (error? (rs 9)))
          (is (str/includes? (text (rs 9)) "timed out after 1000 ms"))
          (is (str/includes? (text (rs 10)) "3")))
        (testing "prepl eval"
          (is (str/includes? (text (rs 11)) ":pout"))
          (is (str/includes? (text (rs 11)) "3"))
          (is (error? (rs 12)))
          (is (str/includes? (text (rs 12)) "Divide by zero"))
          (is (str/includes? (text (rs 13)) "\"clojure.string\"")))
        (testing "list and disconnect"
          (is (str/includes? (text (rs 14)) "n: nrepl at 127.0.0.1:1693"))
          (is (str/includes? (text (rs 14)) "p: prepl"))
          (is (str/includes? (text (rs 15)) "Disconnected p"))
          (is (error? (rs 16)))
          (is (str/includes? (text (rs 16)) "No connection named p")))
        (testing "port_file, and names stay unique"
          (is (str/includes? (text (rs 17)) "Connected. f: nrepl"))
          (is (str/includes? (text (rs 18)) "2"))
          (is (error? (rs 19))))
        (testing "repl_eval proposes a delimiter repair instead of running it"
          (is (error? (rs 20)))
          (is (str/includes? (text (rs 20)) "Not run"))
          (is (str/includes? (text (rs 20)) "(inc x))")))))))

(deftest mcp-tool-selection-test
  (let [list-tools (fn [& flags]
                     (let [out (apply tu/bb (json/generate-string {:jsonrpc "2.0" :id 1 :method "tools/list"})
                                      "mcp" flags)]
                       (mapv :name (-> out str/trim (json/parse-string true) :result :tools))))]
    (testing "--tools keeps only the named tools"
      (is (= ["doc" "repl_list"] (list-tools "--tools" "repl_list,doc"))))
    (testing "--disable-tools takes tools out"
      (let [names (list-tools "--disable-tools" "eval,repl_eval")]
        (is (some #{"doc"} names))
        (is (not-any? #{"eval" "repl_eval"} names))))))

(deftest mcp-search-categories-test
  (let [search (fn [q]
                 (-> (tu/bb (json/generate-string
                             {:jsonrpc "2.0" :id 1 :method "tools/call"
                              :params {:name "search" :arguments {:query q}}})
                            "mcp")
                     str/trim (json/parse-string true) :result :content first :text))
        listing (search "")
        names (keep #(second (re-matches #"(\S+) - .*" %)) (str/split-lines listing))]
    (testing "an empty search lists the categories"
      (is (str/includes? listing "json - JSON"))
      (is (< 20 (count names))))
    (testing "every key var of every category resolves"
      (doseq [n names
              :let [detail (search n)]]
        (is (str/starts-with? detail (str "## " n ": ")))
        (is (not (str/includes? detail "(not found)")) detail)))))

(deftest mcp-delimiter-repair-test
  (let [run (fn [& flags]
              (let [out (apply tu/bb (str/join "\n" (map json/generate-string
                                                         [(call 1 "eval" {:code "(let [x 1]\n  (+ x 2"})
                                                          (call 2 "eval" {:code "(loop [] (recur))" :timeout_ms 300})]))
                               "mcp" flags)]
                (into {} (map (comp (juxt :id identity) #(json/parse-string % true)))
                      (remove str/blank? (str/split-lines out)))))
        rs (run)
        off (run "--no-repair")]
    (testing "code that fails to read on a delimiter is repaired from its indentation"
      (is (not (error? (rs 1))))
      (is (str/includes? (text (rs 1)) "delimiters repaired"))
      (is (str/includes? (text (rs 1)) "(+ x 2))"))
      (is (str/includes? (text (rs 1)) "3")))
    (testing "--no-repair reports the read error"
      (is (error? (off 1)))
      (is (not (str/includes? (text (off 1)) "repaired"))))
    (testing "a timeout says how long the code ran"
      (is (str/includes? (text (rs 2)) "the code ran"))
      (is (str/includes? (text (rs 2)) "ms running")))))
