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
                   "isolated_eval" "list_envs" "env_history" "export_script" "env_load"
                   "about"])))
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
      (is (str/includes? (text (rs 15)) "default (ns user, "))
      (is (str/includes? (text (rs 15)) "other (ns user, "))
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

(deftest mcp-fiddle-log-test
  (let [dir (str (java.nio.file.Files/createTempDirectory
                  "bb-mcp" (make-array java.nio.file.attribute.FileAttribute 0)))
        script (str dir "/fiddle.clj")
        rs (mcp (call 1 "eval_persist" {:code "(require '[clojure.string :as str])\n(defn greet [n] (str \"hi \" n))" :env "f"})
                (call 2 "eval_persist" {:code "(greet \"a\")" :env "f"})
                (call 3 "eval_persist" {:code "(defn greet [n] (str/upper-case (str \"hello \" n)))" :env "f"})
                (call 4 "eval_persist" {:code "(/ 1 0)" :env "f"})
                (call 5 "eval" {:code "(def discarded 1)" :env "f"})
                (call 6 "eval_persist" {:code "(ns app.core)\n(defmulti kind identity)\n(defmethod kind 1 [_] :one)" :env "f"})
                (call 7 "eval_persist" {:code "(defmethod kind 1 [_] :uno)" :env "f"})
                (call 8 "eval_persist" {:code "(def y 2)" :env "f" :ns "user"})
                (call 9 "eval_persist" {:code "(println (user/greet \"done\") (kind 1) user/y)" :env "f"})
                (call 10 "env_history" {:env "f"})
                (call 11 "export_script" {:env "f"})
                (call 12 "export_script" {:env "f" :path script :last_def_only true})
                (call 13 "export_script" {:env "f" :path script})
                (call 14 "env_load" {:env "g" :path script})
                (call 15 "eval_persist" {:env "g" :code "[(str *ns*) (kind 1) (user/greet 1)]"})
                (call 16 "env_load" {:env "g" :path script})
                (call 17 "env_history" {:env "g"})
                (call 18 "export_script" {:env "nope"}))]
    (testing "env_history lists eval_persist calls, marks failures, skips eval"
      (let [t (text (rs 10))]
        (is (str/includes? t "[4] ns user FAILED"))
        (is (str/includes? t "[5] ns user -> app.core"))
        (is (str/includes? t "[7] ns user\n(def y 2)"))
        (is (not (str/includes? t "discarded")))))
    (testing "export_script returns a script with in-ns where the namespace changed"
      (let [t (text (rs 11))]
        (is (str/starts-with? t "--- manifest ---"))
        (is (str/includes? t "--- script ---\n#!/usr/bin/env bb"))
        (is (str/includes? t "(defn greet [n] (str \"hi \" n))"))
        (is (not (str/includes? t "(/ 1 0)")))
        (is (str/includes? t "(in-ns 'user)\n(def y 2)"))
        (is (str/includes? t "(in-ns 'app.core)\n(println"))))
    (testing "last_def_only keeps the final draft where the first one was"
      (is (str/includes? (text (rs 12)) "superseded"))
      (let [s (slurp script)]
        (is (not (str/includes? s "\"hi \"")))
        (is (< (str/index-of s "str/upper-case") (str/index-of s "(greet \"a\")")))
        (is (not (str/includes? s ":one")))
        (is (str/includes? s ":uno"))))
    (testing "export_script does not overwrite without overwrite=true"
      (is (true? (-> (rs 13) :result :isError))))
    (testing "the exported script runs with bb"
      (is (str/includes? (test-utils/bb nil script) "HELLO DONE :uno 2")))
    (testing "env_load starts an environment from a file"
      (is (str/includes? (text (rs 14)) "HELLO DONE :uno 2"))
      (is (str/includes? (text (rs 15)) "[\"app.core\" :uno \"HELLO 1\"]"))
      (is (true? (-> (rs 16) :result :isError)))
      (is (str/includes? (text (rs 17)) "loaded from")))
    (testing "export_script of an environment without a log is an error"
      (is (true? (-> (rs 18) :result :isError))))))

(deftest mcp-export-selected-vars-test
  (let [dir (str (java.nio.file.Files/createTempDirectory
                  "bb-mcp" (make-array java.nio.file.attribute.FileAttribute 0)))
        script (str dir "/selected.clj")
        main-script (str dir "/main.clj")
        rs (mcp (call 1 "eval_persist" {:env "sel" :code "(ns app.util (:require [clojure.string :as str]))\n(defn slug [s] (str/lower-case s))\n(def junk (range 3))"})
                (call 2 "eval_persist" {:env "sel" :code "(ns app.core (:require [app.util :as u]))\n(defn title [s] (str \"# \" s))"})
                (call 3 "eval_persist" {:env "sel" :code "(title \"probe\")"})
                (call 4 "eval_persist" {:env "sel" :code "(defn title [s] (str \"## \" (u/slug s)))"})
                (call 5 "eval_persist" {:env "sel" :code "(defmulti fmt :k) (defmethod fmt :a [_] (title \"A\")) (defmethod fmt :a [_] (title \"AA\"))"})
                (call 6 "eval_persist" {:code "(defn even2? [n] (if (zero? n) true (odd2? (dec n))))" :env "x"})
                (call 7 "eval_persist" {:env "sel" :code "(declare odd2?) (defn even2? [n] (if (zero? n) true (odd2? (dec n)))) (defn odd2? [n] (if (zero? n) false (even2? (dec n))))"})
                (call 8 "eval_persist" {:env "sel" :code "(defn report [xs] (mapv #(vector (title %) (even2? (count %))) xs))\n(def big-probe (report [\"Ab\"]))\n(defrecord P [a])\n(defn mk [] (->P (fmt {:k :a})))\n(defn unused [] 1)"})
                (call 9 "export_script" {:env "sel" :vars ["report" "app.core/mk"] :path script})
                (call 10 "export_script" {:env "sel" :vars ["nope"]})
                (call 11 "eval_persist" {:env "sel" :code "(defn main [& args] (println (report args)))"})
                (call 12 "export_script" {:env "sel" :main "main"})
                (call 13 "export_script" {:env "sel" :main "main" :path main-script})
                (call 14 "env_load" {:env "sel2" :path main-script})
                (call 15 "source" {:symbol "title" :env "sel"})
                (call 16 "source" {:symbol "app.core/title" :env "sel"})
                (call 17 "source" {:symbol "nope" :env "sel"}))]
    (testing "only the selected vars, their final drafts and their dependencies"
      (is (not (-> (rs 9) :result :isError)) (text (rs 9)))
      (let [s (slurp script)]
        (is (str/includes? s "(ns app.util"))
        (is (str/includes? s "(defn title [s] (str \"## \" (u/slug s)))"))
        (is (str/includes? s "(declare even2?)"))
        (is (str/includes? s "(defmethod fmt :a [_] (title \"AA\"))"))
        (doseq [left-out ["junk" "probe" "big-probe" "unused" "\"# \"" "\"A\")"]]
          (is (not (str/includes? s left-out)) left-out))
        (is (< (str/index-of s "defn slug") (str/index-of s "defn title")
               (str/index-of s "defn report")))))
    (testing "the selected script runs"
      (spit script "\n(in-ns 'app.core)\n(prn (report [\"Ab\" \"C\"]) (:a (mk)))" :append true)
      (is (str/includes? (test-utils/bb nil script)
                         "[[\"## ab\" true] [\"## c\" false]] \"## aa\"")))
    (testing "an unknown var is an error"
      (is (true? (-> (rs 10) :result :isError)))
      (is (str/includes? (text (rs 10)) "nope")))
    (testing "main exports an entry point that runs only when bb runs the file"
      (is (str/includes? (text (rs 12)) "(apply main *command-line-args*)"))
      (is (str/includes? (text (rs 12)) "preview only"))
      (is (not (str/includes? (text (rs 12)) "defn mk")))
      (is (not (str/includes? (text (rs 12)) "defmethod")) "no defmethods of multis main does not use")
      (is (str/includes? (text (rs 13)) "working directory"))
      (is (str/includes? (test-utils/bb nil main-script "Ab" "C")
                         "[[## ab true] [## c false]]"))
      (is (not (str/includes? (text (rs 14)) "## ab"))))
    (testing "source with env returns the latest logged draft"
      (is (str/includes? (text (rs 15)) "(defn title [s] (str \"## \" (u/slug s)))"))
      (is (not (str/includes? (text (rs 15)) "\"# \"")))
      (is (str/includes? (text (rs 16)) "u/slug"))
      (is (true? (-> (rs 17) :result :isError))))))
