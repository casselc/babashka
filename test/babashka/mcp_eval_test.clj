(ns babashka.mcp-eval-test
  (:require
   [babashka.test-utils :as tu]
   [cheshire.core :as json]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]))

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

(deftest persisted-fn-deadline-test
  (testing "a function keeps working after the deadline of the eval that defined it"
    (let [rs (mcp (call 1 "eval_persist" {:env "d" :timeout_ms 200 :code "(defn ping [] :pong) (ping)"})
                  ;; outlast the first deadline
                  (call 2 "eval" {:env "d" :timeout_ms 400 :code "(loop [] (recur))"})
                  (call 3 "eval" {:env "d" :code "(ping)"})
                  (call 4 "eval_persist" {:env "d" :code "(ping)"}))]
      (is (str/includes? (text (rs 1)) ":pong"))
      (is (-> (rs 2) :result :isError))
      (is (not (-> (rs 3) :result :isError)) (text (rs 3)))
      (is (str/includes? (text (rs 3)) ":pong"))
      (is (str/includes? (text (rs 4)) ":pong")))))
