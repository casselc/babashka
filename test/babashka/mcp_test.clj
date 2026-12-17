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
                (call 5 "eval" {:code "(println :printed) (def x 41)"})
                (call 6 "eval" {:code "(inc x)"})
                (call 7 "eval" {:code "(/ 1 0)"})
                (call 8 "list_classes" {:filter "java.time.LocalDate$"})
                {:jsonrpc "2.0" :id 9 :method "no/such-method"})]
    (testing "a notification gets no response"
      (is (= #{1 2 3 4 5 6 7 8 9} (set (keys rs)))))
    (testing "initialize"
      (is (= "2025-06-18" (-> (rs 1) :result :protocolVersion)))
      (is (= "babashka" (-> (rs 1) :result :serverInfo :name))))
    (testing "tools/list"
      (is (every? (set (map :name (-> (rs 2) :result :tools)))
                  ["search" "apropos" "find_doc" "doc" "source" "list_namespaces"
                   "ns_publics" "list_classes" "complete" "eval"])))
    (testing "doc and search"
      (is (str/includes? (text (rs 3)) "clojure.string/join"))
      (is (str/includes? (text (rs 4)) "babashka.fs/glob")))
    (testing "eval keeps state, captures output and flags errors"
      (is (str/includes? (text (rs 5)) ":printed"))
      (is (str/includes? (text (rs 6)) "42"))
      (is (true? (-> (rs 7) :result :isError)))
      (is (str/includes? (text (rs 7)) "Divide by zero")))
    (testing "classes"
      (is (str/includes? (text (rs 8)) "java.time.LocalDate")))
    (testing "unknown method"
      (is (= -32601 (-> (rs 9) :error :code))))))
