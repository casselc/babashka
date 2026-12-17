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
    (testing "a nonzero exit is a result, not a tool error"
      (is (false? (-> (rs 1) :result :isError))))
    (is (str/includes? t "--- exit 3 (nonzero)"))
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

(deftest background-eval-test
  (let [rs (mcp (call 1 "eval_persist" {:env "bg" :background true
                                        :code "(dotimes [i 3] (println :slice i) (Thread/sleep 300)) :done"})
                (call 2 "eval_status" {:id "1" :wait_ms 20000})
                (call 3 "eval" {:background true :code "(loop [] (recur))"})
                (call 4 "eval_cancel" {:id "2"})
                (call 5 "eval" {:code "(+ 1 2)"})
                (call 6 "eval_status" {}))]
    (testing "a background eval returns a job id, and eval_status its result"
      (is (str/includes? (text (rs 1)) "Started job 1"))
      (is (str/includes? (text (rs 2)) "finished after"))
      (is (str/includes? (text (rs 2)) ":slice 2"))
      (is (str/includes? (text (rs 2)) ":done")))
    (testing "eval_cancel stops a busy loop and frees the eval lock"
      (is (str/includes? (text (rs 4)) "Cancelled"))
      (is (str/includes? (text (rs 5)) "3")))
    (testing "eval_status lists jobs"
      (is (str/includes? (text (rs 6)) "1: eval_persist in env bg, finished")))))

(deftest run-script-background-test
  (let [slow (java.io.File/createTempFile "bb-mcp-slow" ".clj")
        forever (java.io.File/createTempFile "bb-mcp-forever" ".clj")
        _ (spit slow "(dotimes [i 3] (println :slice i) (Thread/sleep 300))")
        _ (spit forever "(loop [] (Thread/sleep 100) (recur))")
        rs (mcp (call 1 "run_script" {:path (str slow) :background true})
                (call 2 "eval_status" {:id "1" :wait_ms 20000})
                (call 3 "run_script" {:path (str forever) :background true})
                (call 4 "eval_cancel" {:id "2"})
                (call 5 "run_script" {:path (str forever) :timeout_ms 500}))]
    (.delete slow)
    (.delete forever)
    (is (str/includes? (text (rs 1)) "Started job 1"))
    (is (str/includes? (text (rs 2)) "--- exit 0"))
    (is (str/includes? (text (rs 2)) ":slice 2"))
    (is (str/includes? (text (rs 4)) "cancelled"))
    (is (str/includes? (text (rs 5)) "timed out"))))

(deftest hints-test
  (let [msgs [(call 1 "eval_persist" {:env "h" :code "(defn f [] 1)"})
              (call 2 "eval_persist" {:env "h" :code "(defn f [] 2)"})
              (call 3 "eval_persist" {:env "h" :code "(defn g [] (f))"})
              (call 4 "eval_persist" {:env "h" :code "(defn f [] 3)"})
              (call 5 "eval_persist" {:env "h" :code "(def x 1)"})]
        rs (apply mcp msgs)]
    (testing "a redefinition points to source with the env"
      (is (str/includes? (text (rs 2)) "tip: source {symbol: \"f\", env: \"h\"}")))
    (testing "the third call suggests export_script"
      (is (str/includes? (text (rs 3)) "tip: export_script")))
    (testing "each tip shows once per environment"
      (is (not (str/includes? (text (rs 1)) "tip:")))
      (is (not (str/includes? (text (rs 4)) "tip:")))
      (is (not (str/includes? (text (rs 5)) "tip:")))))
  (testing "export_script with a path suggests run_script"
    (let [f (java.io.File/createTempFile "bb-mcp-hint" ".clj")
          rs (mcp (call 1 "eval_persist" {:env "h" :code "(defn f [] 1)"})
                  (call 2 "export_script" {:env "h" :path (str f) :overwrite true}))]
      (.delete f)
      (is (str/includes? (text (rs 2)) "tip: run_script"))))
  (testing "--no-hints turns tips off"
    (let [out (tu/bb (str/join "\n" (map json/generate-string
                                          [(call 1 "eval_persist" {:code "(defn f [] 1)"})
                                           (call 2 "eval_persist" {:code "(defn f [] 2)"})]))
                     "mcp" "--no-hints")]
      (is (str/includes? out "#'user/f"))
      (is (not (str/includes? out "tip:"))))))

(deftest parallel-envs-test
  (let [rs (mcp (call 1 "eval" {:env "busy" :background true :timeout_ms 4000 :code "(loop [] (recur))"})
                (call 2 "eval" {:env "other" :code "(+ 1 2)"})
                (call 3 "isolated_eval" {:code "(+ 2 2)"})
                (call 4 "eval" {:env "busy" :timeout_ms 300 :code "(+ 3 3)"})
                (call 5 "list_envs" {})
                (call 6 "eval_cancel" {:id "1"}))]
    (testing "a busy environment does not block others"
      (is (str/includes? (text (rs 2)) "3"))
      (is (str/includes? (text (rs 3)) "4")))
    (testing "an eval waiting on its own environment says what holds it"
      (is (-> (rs 4) :result :isError))
      (is (str/includes? (text (rs 4)) "env busy"))
      (is (str/includes? (text (rs 4)) "(job 1)"))
      (is (str/includes? (text (rs 4)) "other environments")))
    (testing "list_envs shows the busy environment and where logs are saved"
      (is (str/includes? (text (rs 5)) "busy: env busy"))
      (is (str/includes? (text (rs 5)) "This server started")))))

(deftest export-manifest-and-saved-env-test
  (let [rs (mcp (call 1 "eval_persist" {:env "man" :code "(defn helper [x] (inc x))\n(def setup (println :side))\n(defn report [] (helper 1))\n(println :stale)"})
                (call 2 "export_script" {:env "man" :vars ["report"]})
                (call 3 "export_script" {:env "man"})
                (call 4 "list_envs" {}))
        selected (text (rs 2))
        whole (text (rs 3))
        saved-dir (second (re-find #"saved under (\S+)\." (text (rs 4))))]
    (testing "a vars preview separates selected vars from dependencies"
      (is (str/includes? selected "selected: report"))
      (is (str/includes? selected "dependencies pulled in: helper"))
      (is (str/includes? selected "runs when loaded: definitions only")))
    (testing "a whole-log preview flags code that runs at load"
      (is (str/includes? whole "(println :stale)  [may have side effects: println]"))
      (is (str/includes? whole "(def setup (println :side))  [may have side effects: println]")))
    (testing "eval_persist logs are saved to disk"
      (is saved-dir)
      (is (str/includes? (slurp (str saved-dir "/man.clj")) "(defn report [] (helper 1))")))))

(deftest resource-bounds-test
  (testing "idle environments past the limit are dropped, their logs kept on disk"
    (let [rs (apply mcp (concat (for [i (range 33)]
                                  (call i "eval_persist" {:env (str "e" i) :code "(def a 1)"}))
                                [(call 100 "list_envs" {})]))
          t (text (rs 100))]
      (is (str/includes? t "Dropped after"))
      (is (re-find #"e0: \S+e0\.clj" t))
      (is (not (str/includes? t "e0 (ns")))
      (is (str/includes? t "e32 (ns"))))
  (testing "output past the buffer limit is not kept"
    (let [rs (mcp (call 1 "eval" {:code "(dotimes [_ 1100] (println (apply str (repeat 999 \"x\"))))"}))]
      (is (str/includes? (text (rs 1)) "were not kept"))))
  (testing "an env log drops its oldest evals past its size limit"
    (let [big (str "(def s \"" (apply str (repeat 600000 "y")) "\")")
          rs (mcp (call 1 "eval_persist" {:env "big" :code big})
                  (call 2 "eval_persist" {:env "big" :code big})
                  (call 3 "env_history" {:env "big"}))]
      (is (str/includes? (text (rs 3)) "1 oldest"))))
  (testing "job results are removed when the server exits"
    (let [rs (mcp (call 1 "eval" {:background true :code "1"})
                  (call 2 "eval_status" {:id "1" :wait_ms 5000}))
          log (second (re-find #"written to (\S+)\.$" (text (rs 1))))]
      (is log)
      (is (not (.exists (java.io.File. ^String log)))))))

(deftest export-guidance-test
  (let [dir (str (java.nio.file.Files/createTempDirectory "bb-mcp-guide" (make-array java.nio.file.attribute.FileAttribute 0)))
        path (str dir "/sub/out.clj")
        rs (mcp (call 1 "eval_persist" {:env "g" :code "(defn clean [s] s)\n(defn report [] (clean 1))\n(defn main [] (report))"})
                (call 2 "eval_persist" {:env "g" :code "(/ 1 0)"})
                (call 3 "export_script" {:env "g" :main "main" :path path})
                (call 4 "eval_persist" {:env "g" :code "(defn clean [s] (str s))"})
                (call 5 "env_history" {:env "g"})
                (call 6 "export_script" {:env "g" :main "main" :path path :overwrite true}))
        written (text (rs 3))]
    (testing "the manifest says why each dependency is there and warns about main's arity"
      (is (str/includes? written "clean (used by report), report (used by main)"))
      (is (str/includes? written "main takes no & args")))
    (testing "writing names the folder it created, or the file it replaced"
      (is (str/includes? written "(created folder "))
      (is (str/includes? (text (rs 6)) "(replaced the existing file)")))
    (testing "env_history sums up definitions, failures and changes since the export"
      (is (str/includes? (text (rs 5)) "Defines: clean, report, main. 1 failed evals."))
      (is (str/includes? (text (rs 5)) "1 evals, (re)defining clean.")))))

(deftest long-call-does-not-block-test
  (let [out (tu/bb (str/join "\n" (map json/generate-string
                                        [(call 1 "eval_persist" {:env "slow" :timeout_ms 4000 :code "(loop [] (recur))"})
                                         (call 2 "list_envs" {})
                                         (call 4 "eval" {:env "other" :code "(+ 2 2)"})
                                         (call 5 "eval" {:env "c" :timeout_ms 60000 :code "(loop [] (recur))"})
                                         {:jsonrpc "2.0" :method "notifications/cancelled"
                                          :params {:requestId 5 :reason "test"}}
                                         ;; waits its turn behind call 1
                                         (call 3 "eval" {:env "slow" :code "(+ 1 2)"})
                                         (call 6 "env_history" {:env "slow"})]))
                   "mcp")
        msgs (map #(json/parse-string % true) (remove str/blank? (str/split-lines out)))
        ids (map :id msgs)
        by-id (into {} (map (juxt :id identity) msgs))]
    (testing "list_envs and evals in other environments answer while an eval runs"
      (is (< (.indexOf ids 2) (.indexOf ids 1)))
      (is (< (.indexOf ids 4) (.indexOf ids 1)))
      (is (str/includes? (text (by-id 2)) "request 1: eval_persist (env slow)")))
    (testing "requests for the same environment keep their order"
      (is (< (.indexOf ids 1) (.indexOf ids 3)))
      (is (str/includes? (text (by-id 3)) "3"))
      (is (str/includes? (text (by-id 6)) "(loop [] (recur))")))
    (testing "a cancel notification stops a running call"
      (is (str/includes? (text (by-id 5)) "Cancelled")))))
