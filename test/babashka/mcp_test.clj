(ns babashka.mcp-test
  (:require
   [babashka.test-utils :as test-utils]
   [cheshire.core :as json]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]))

(defn- mcp
  "Sends msgs to `bb mcp` on stdin, returns the parsed responses by id."
  [& msgs]
  (let [out (test-utils/bb (str/join "\n" (map json/generate-string msgs)) "mcp")]
    (into {}
          (comp (remove str/blank?)
                (map #(json/parse-string % true))
                (map (juxt :id identity)))
          (str/split-lines out))))

(defn- call [id tool args]
  {:jsonrpc "2.0" :id id :method "tools/call" :params {:name tool :arguments args}})

(defn- text [resp]
  (-> resp :result :content first :text))

(deftest mcp-stdio-test
  (let [rs (mcp {:jsonrpc "2.0" :id 1 :method "initialize"
                 :params {:protocolVersion "2025-06-18" :capabilities {}
                          :clientInfo {:name "test" :version "0"}}}
                {:jsonrpc "2.0" :method "notifications/initialized"}
                {:jsonrpc "2.0" :id 2 :method "tools/list"}
                (call 3 "doc" {:symbol "clojure.string/join"})
                (call 4 "search" {:query "glob"})
                (call 5 "eval_persist" {:code "(println :printed) (def x 41) (defn f [] x)"})
                (call 6 "eval_persist" {:code "(inc x)"})
                (call 7 "eval" {:code "(/ 1 0)"})
                (call 8 "list_classes" {:filter "java.time.LocalDate$"})
                {:jsonrpc "2.0" :id 9 :method "no/such-method"}
                (call 10 "eval" {:code "(def x 1) (def y 2) [(f) y]"})
                (call 11 "eval" {:code "[x (f) (resolve 'y)]"})
                (call 12 "eval_persist" {:code "(resolve 'x)" :env "other"})
                (call 13 "isolated_eval" {:code "[(resolve 'x) (str (java.time.LocalDate/of 2026 1 2))]"})
                (call 14 "eval" {:code "(System/exit 3)"})
                (call 15 "list_envs" {})
                (call 16 "search" {:query "html"})
                (call 17 "about" {})
                (call 18 "eval_persist" {:code "(def a (atom 0)) (defmulti m identity) (defmethod m 1 [_] :one)"})
                (call 19 "eval" {:code "(swap! a inc) (defmethod m 2 [_] :two) (alter-var-root #'clojure.core/str (constantly 1))"})
                (call 20 "eval" {:code "[@a (sort (keys (methods m))) (str 1)]"})
                (call 21 "eval" {:code "(loop [] (recur))" :timeout_ms 500})
                (call 22 "eval" {:code "(inc 1)" :timeout_ms 2000}))]
    (testing "a notification gets no response"
      (is (= (set (range 1 23)) (set (keys rs)))))
    (testing "initialize"
      (is (= "2025-06-18" (-> (rs 1) :result :protocolVersion)))
      (is (= "babashka" (-> (rs 1) :result :serverInfo :name))))
    (testing "tools/list"
      (is (every? (set (map :name (-> (rs 2) :result :tools)))
                  ["search" "apropos" "find_doc" "doc" "source" "list_namespaces"
                   "ns_publics" "list_classes" "complete" "eval" "eval_persist"
                   "isolated_eval" "list_envs" "about"])))
    (testing "doc and search"
      (is (str/includes? (text (rs 3)) "clojure.string/join"))
      (is (str/includes? (text (rs 4)) "babashka.fs/glob")))
    (testing "eval_persist keeps state, captures output and flags errors"
      (is (str/includes? (text (rs 5)) ":printed"))
      (is (str/includes? (text (rs 6)) "42"))
      (is (true? (-> (rs 7) :result :isError)))
      (is (str/includes? (text (rs 7)) "Divide by zero")))
    (testing "eval sees the environment but discards its changes"
      (is (str/includes? (text (rs 10)) "[1 2]"))
      (is (str/includes? (text (rs 11)) "[41 41 nil]")))
    (testing "environments are isolated"
      (is (str/includes? (text (rs 12)) "nil"))
      (is (str/includes? (text (rs 13)) "[nil \"2026-01-02\"]")))
    (testing "eval refuses to end the server's process"
      (is (true? (-> (rs 14) :result :isError)))
      (is (str/includes? (text (rs 14)) ":babashka/exit")))
    (testing "list_envs, search hints and about"
      (is (str/includes? (text (rs 15)) "default (ns user)"))
      (is (str/includes? (text (rs 15)) "other (ns user)"))
      (is (str/includes? (text (rs 16)) "Jsoup"))
      (is (str/includes? (text (rs 17)) "babashka")))
    (testing "discarded evals restore atoms and multimethods, protect built-ins"
      (is (str/includes? (text (rs 19)) "read-only"))
      (is (str/includes? (text (rs 19)) "Note: this code uses"))
      (is (str/includes? (text (rs 20)) "[0 (1) \"1\"]")))
    (testing "a busy loop is stopped at the timeout"
      (is (str/includes? (text (rs 21)) "Timed out"))
      (is (str/includes? (text (rs 22)) "2")))
    (testing "classes"
      (is (str/includes? (text (rs 8)) "java.time.LocalDate")))
    (testing "unknown method"
      (is (= -32601 (-> (rs 9) :error :code))))))
