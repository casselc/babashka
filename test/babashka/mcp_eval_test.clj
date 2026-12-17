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

(deftest timeout-location-test
  (let [rs (mcp (call 1 "eval" {:timeout_ms 300 :code "(defn spin [] (loop [] (recur)))\n(inc 1)\n(spin)"}))]
    (is (str/includes? (text (rs 1)) "the form at line 3: (spin)"))))

(deftest run-script-test
  (let [f (java.io.File/createTempFile "bb-mcp" ".clj")
        _ (spit f "(println :out *command-line-args*)\n(binding [*out* *err*] (println :err))\n(System/exit 3)\n")
        rs (mcp (call 1 "run_script" {:path (str f) :args ["a" "b"]}))
        t (text (rs 1))]
    (.delete f)
    (is (-> (rs 1) :result :isError))
    (is (str/includes? t "--- exit 3"))
    (is (str/includes? t ":out (a b)"))
    (is (str/includes? t ":err"))))

(deftest progress-notifications-test
  (let [out (tu/bb (json/generate-string
                    {:jsonrpc "2.0" :id 1 :method "tools/call"
                     :params {:name "eval" :_meta {:progressToken "p1"}
                              :arguments {:code "(dotimes [i 3] (println :tick i) (Thread/sleep 600)) :done"}}})
                   "mcp")
        msgs (map #(json/parse-string % true) (remove str/blank? (str/split-lines out)))
        notes (filter #(= "notifications/progress" (:method %)) msgs)]
    (testing "a long eval reports progress with its new output"
      (is (seq notes))
      (is (every? #(= "p1" (-> % :params :progressToken)) notes))
      (is (apply < 0 (map #(-> % :params :progress) notes)))
      (is (some #(str/includes? (-> % :params :message) ":tick") notes)))
    (testing "the result still comes last"
      (is (= 1 (:id (last msgs))))
      (is (str/includes? (-> (last msgs) :result :content first :text) ":done")))))
