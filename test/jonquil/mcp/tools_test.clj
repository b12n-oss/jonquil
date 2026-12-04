(ns jonquil.mcp.tools-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [jonquil.debugger :as debugger]
            [jonquil.dialect :as dialect]
            [jonquil.evaluator :as ev]
            [jonquil.file-tree :as ft]
            [jonquil.mcp.tools :as tools]
            [jonquil.runtime-registry :as registry]
            [jonquil.world]
            [temp-dirs]))

(use-fixtures :once temp-dirs/fixture)

;; Made on first use, not at load: temp-dirs' fixture deletes every recorded
;; directory when any namespace's tests end, and all test namespaces load first.
(def ^:private env
  (delay
    (let [dir (temp-dirs/temp-dir! "jonquil-mcp-test-")
          settings-path (str (io/file (temp-dirs/temp-dir! "jonquil-mcp-test-") "settings.edn"))]
      (spit (io/file dir "deps.edn") "{}")
      ;; In process, so jolt test starts no Jolt child (a deps.edn project
      ;; otherwise runs out of process; jolt mcp:smoke covers that path).
      (spit (io/file dir ".jonquil.edn") "{:runtime :in-process}")
      {:dir dir
       :t (tools/make-tools {:dir dir :settings-path settings-path})})))

(defn- dir [] (:dir @env))

(defn- call [name args] ((:call (:t @env)) name args))

(deftest defs-name-fifteen-tools
  (is (= ["jonquil_eval" "jonquil_run_file" "jonquil_test" "jonquil_check_brackets"
          "jonquil_doc" "jonquil_complete" "jonquil_namespaces" "jonquil_vars" "jonquil_apropos" "jonquil_frames"
          "jonquil_changed" "jonquil_run_changed" "jonquil_world_save" "jonquil_world_restore" "jonquil_project"]
         (map #(get % "name") (:defs (:t @env)))))
  (is (every? #(vector? (get-in % ["inputSchema" "required"])) (:defs (:t @env)))))

(defn- plain [r] (dissoc r :data))

(deftest eval-value-and-output
  (is (= {:text "hi\n=> 3" :error? false}
         (plain (call "jonquil_eval" {"code" "(println \"hi\") (+ 1 2)"})))))

(deftest eval-data-names-the-parts
  ;; the tests share one session and run in no fixed order (Jolt v0.8.32
  ;; runs them in hash order), so an earlier one may have left another ns
  (call "jonquil_eval" {"code" "(in-ns 'user)"})
  (let [d (:data (call "jonquil_eval" {"code" "(println \"hi\") (+ 1 2)"}))]
    (is (= {"status" "ok" "output" "hi\n" "value" "3" "ns" "user"} (dissoc d "ms")))
    (is (nat-int? (get d "ms")))))

(deftest eval-data-keeps-stderr-apart
  (let [d (:data (call "jonquil_eval" {"code" "(println \"o\") (binding [*out* *err*] (println \"e\")) 1"}))]
    (is (= "o\ne\n" (get d "output")))
    (is (= "e\n" (get d "err")))))

(deftest eval-error-data
  (let [d (:data (call "jonquil_eval" {"code" "(/ 1 0)"}))]
    (is (= "error" (get d "status")))
    (is (not (contains? d "value")))
    (is (str/includes? (get-in d ["error" "message"]) "Divide by zero"))
    (is (str/includes? (get-in d ["error" "type"]) "ArithmeticException"))))

(deftest eval-timeout-data
  (let [d (:data (call "jonquil_eval" {"code" "(println \"p\") (loop [] (recur))" "timeout_ms" 300}))]
    (is (= "timeout" (get d "status")))
    (is (= "p\n" (get d "output")))
    (is (>= (get d "ms") 300))))

(deftest eval-output-is-capped
  (let [r (call "jonquil_eval" {"code" "(dotimes [_ 100] (print \"0123456789\")) :done"
                                "max_output_chars" 25})]
    (is (= (str "; 975 earlier characters of output dropped\n"
                "5678901234567890123456789\n=> :done")
           (:text r)))
    (is (= 975 (get-in r [:data "dropped_chars"])))
    (is (= 25 (count (get-in r [:data "output"]))))
    (is (not (:error? r)))))

(deftest eval-error-is-error
  (let [r (call "jonquil_eval" {"code" "(/ 1 0)"})]
    (is (:error? r))
    (is (str/includes? (:text r) "Divide by zero"))))

(deftest eval-keeps-state
  (call "jonquil_eval" {"code" "(def x 41)"})
  (is (str/ends-with? (:text (call "jonquil_eval" {"code" "(inc x)"})) "=> 42")))

(deftest eval-timeout-interrupts
  (let [t0 (System/currentTimeMillis)
        r (call "jonquil_eval" {"code" "(loop [] (recur))" "timeout_ms" 300})]
    (is (< (- (System/currentTimeMillis) t0) 6000))
    (is (:error? r))
    (is (str/includes? (:text r) "300"))
    (is (= "=> 2" (:text (call "jonquil_eval" {"code" "(+ 1 1)"}))))))

(deftest eval-print-without-newline
  (is (= "x\n=> 1" (:text (call "jonquil_eval" {"code" "(print \"x\") 1"})))))

(deftest stuck-evaluation-is-evicted
  (let [d (temp-dirs/temp-dir! "jonquil-mcp-test-")
        _ (spit (io/file d "deps.edn") "{}")
        ;; The fresh evaluator after the eviction stays in process too.
        _ (spit (io/file d ".jonquil.edn") "{:runtime :in-process}")
        k (dialect/selection-key (ft/project-selection d nil))
        stopped (atom false)
        fake (reify ev/Evaluator
               (eval! [_ _ _] nil)
               (start! [_] nil)
               (evaluating? [_] true)
               (waiting-for-input? [_] false)
               (send-input! [_ _] nil)
               (send-eof! [_] nil)
               (history [_] nil)
               (prompt-ns [_] 'user)
               (set-mode! [_ _] nil)
               (complete [_ _] [])
               (lookup [_ _ _ _] nil)
               (limitations [_] [])
               (interrupt! [_] nil)
               (stop! [_] (reset! stopped true) nil))
        tt (tools/make-tools {:dir d :cache (atom {k fake}) :grace-ms 200
                              :settings-path (str (io/file d "s.edn"))})
        r ((:call tt) "jonquil_eval" {"code" "(+ 1 1)" "timeout_ms" 100})]
    (is (:error? r))
    (is (str/includes? (:text r) "fresh one will be started"))
    (is @stopped)
    (is (= "=> 2" (:text ((:call tt) "jonquil_eval" {"code" "(+ 1 1)"}))))))

(deftest eval-needs-code
  (is (thrown? Throwable (call "jonquil_eval" {}))))

(deftest run-file
  (let [f (io/file (dir) "a.clj")]
    (spit f "(ns demo.a) (def y 7) y")
    (let [r (call "jonquil_run_file" {"path" (.getPath f)})]
      (is (false? (:error? r)))
      (is (str/ends-with? (:text r) "=> 7")))))

(deftest run-file-missing-or-dir
  (let [missing (str (io/file (dir) "nope.clj"))]
    (is (thrown-with-msg? Throwable (re-pattern (java.util.regex.Pattern/quote missing))
                          (call "jonquil_run_file" {"path" missing})))
    (is (thrown-with-msg? Throwable (re-pattern (java.util.regex.Pattern/quote (dir)))
                          (call "jonquil_run_file" {"path" (dir)})))))

(deftest check-brackets-ok-and-problem
  (is (= {:text "ok" :error? false} (call "jonquil_check_brackets" {"text" "(+ 1 2)"})))
  (let [r (call "jonquil_check_brackets" {"text" "(+ 1\n(2"})]
    (is (false? (:error? r)))
    (is (str/includes? (:text r) "never closed")))
  (let [f (io/file (dir) "b.clj")]
    (spit f "(+ 1 2")
    (is (str/includes? (:text (call "jonquil_check_brackets" {"path" (.getPath f)}))
                       "never closed")))
  (is (thrown? Throwable (call "jonquil_check_brackets" {}))))

(deftest doc-for-map
  (let [r (call "jonquil_doc" {"symbol" "map"})]
    (is (false? (:error? r)))
    (is (str/includes? (:text r) "map"))
    (is (str/includes? (:text r) "[")))
  (let [r (call "jonquil_doc" {"symbol" "no-such-thing-xyz"})]
    (is (false? (:error? r)))
    (is (seq (:text r)))))

(deftest complete-prefix
  (let [r (call "jonquil_complete" {"prefix" "ma"})
        lines (str/split-lines (:text r))]
    (is (false? (:error? r)))
    (is (some #{"map"} lines))
    (is (<= (count lines) 50)))
  (is (= "No completions for zzqqxx." (:text (call "jonquil_complete" {"prefix" "zzqqxx"})))))

(deftest project-info
  (let [p (temp-dirs/temp-dir! "jonquil-mcp-test-")
        before (count @@#'registry/live)]
    (spit (io/file p ".jonquil.edn") "{:runtime :nrepl}")
    (let [r (call "jonquil_project" {"path" p})]
      (is (false? (:error? r)))
      (is (str/includes? (:text r) "nREPL"))
      (is (str/includes? (:text r) (.getCanonicalPath (io/file p))))
      (is (str/includes? (:text r) "Chosen by: fallback")))
    (is (= before (count @@#'registry/live)))))

(deftest unknown-tool-throws-and-nil-args-count-as-empty
  (let [ex (try (call "jonquil_nope" {}) nil (catch Throwable e e))]
    (is (= "Unknown tool: jonquil_nope" (ex-message ex))))
  (is (= "Missing required argument: symbol"
         (ex-message (try ((:call (:t @env)) "jonquil_doc" nil) nil (catch Throwable e e))))))

(deftest eval-path-picks-the-project
  (let [d (temp-dirs/temp-dir! "jonquil-mcp-test-")
        _ (spit (io/file d ".jonquil.edn") "{:runtime :in-process}")
        f (str (io/file d "a.clj"))
        _ (spit f "(ns a)")
        tt (tools/make-tools {:dir (dir) :settings-path (str (io/file d "s.edn"))})
        asked (atom [])
        select @#'tools/selection]
    (with-redefs [tools/selection (fn [ctx path] (swap! asked conj path) (select ctx path))]
      (is (= {:text "=> 3" :error? false} (plain ((:call tt) "jonquil_eval" {"code" "(+ 1 2)" "path" f}))))
      (is (seq @asked))
      (is (every? #(= (.getCanonicalPath (io/file f)) (.getCanonicalPath (io/file %))) @asked)
          "every project lookup the eval makes is for the path it was given")
      (reset! asked [])
      (is (= {:text "=> 3" :error? false} (plain ((:call tt) "jonquil_eval" {"code" "(+ 1 2)"}))))
      (is (seq @asked))
      (is (every? nil? @asked) "with no path, the lookup is for no path"))))

;; --- jonquil_test ------------------------------------------------------------

(def ^:private core-test-text
  (str "(ns demo.core-test\n"
       "  (:require [clojure.test :refer [deftest is testing]]))\n"
       "\n"
       "(deftest passes (is (= 1 1)))\n"
       "\n"
       "(deftest fails\n"
       "  (testing \"outer\"\n"
       "    (testing \"inner\"\n"
       "      (is (= 1 2) \"msg\"))))\n"
       "\n"
       "(deftest throws\n"
       "  (is (= 1 (/ 1 0))))\n"))

(def ^:private other-tests
  {"noisy_test.clj" (str "(ns demo.noisy-test (:require [clojure.test :refer [deftest is]]))\n"
                         "(deftest noisy (dotimes [_ 100] (print \"0123456789\")) (is true))\n")
   "lazy_test.clj" (str "(ns demo.lazy-test (:require [clojure.test :refer [deftest is]]))\n"
                        "(deftest endless (is (= 1 (range))))\n")
   "outside_test.clj" (str "(ns demo.outside-test (:require [clojure.test :refer [deftest]]))\n"
                           "(deftest outside (throw (ex-info \"boom\" {})))\n")
   "loop_test.clj" (str "(ns demo.loop-test (:require [clojure.test :refer [deftest is]]))\n"
                        "(deftest spins (is (loop [] (recur))))\n")
   "empty_test.clj" "(ns demo.empty-test)\n"})

(defn- test-project!
  "A temp Jolt project, in process, with the demo tests under test/demo."
  []
  (let [dir (temp-dirs/temp-dir! "jonquil-mcp-testtool-")
        demo (io/file dir "test" "demo")]
    (.mkdirs demo)
    (spit (io/file dir "deps.edn") "{:paths [\"src\" \"test\"]}")
    (spit (io/file dir ".jonquil.edn") "{:runtime :in-process}")
    (spit (io/file demo "core_test.clj") core-test-text)
    (doseq [[n text] other-tests] (spit (io/file demo n) text))
    dir))

(def ^:private test-env
  (delay
    (let [dir (test-project!)
          settings-path (str (io/file (temp-dirs/temp-dir! "jonquil-mcp-testtool-") "settings.edn"))]
      {:dir dir :t (tools/make-tools {:dir dir :settings-path settings-path})})))

(defn- run-tests [args] ((:call (:t @test-env)) "jonquil_test" args))

(defn- core-test-file [] (io/file (:dir @test-env) "test" "demo" "core_test.clj"))

(deftest test-runs-a-namespace
  (let [r (run-tests {"ns" "demo.core-test"})
        d (:data r)
        [f t] (get d "failures")]
    (is (not (:error? r)))
    (is (= "failed" (get d "status")))
    (is (= "demo.core-test" (get d "ns")))
    (is (= {"tests" 3 "assertions" 3 "pass" 1 "fail" 1 "error" 1} (get d "counts")))
    (is (= (.getCanonicalPath (core-test-file)) (.getCanonicalPath (io/file (get f "file")))))
    (is (= ["fails" "fail" 9 ["outer" "inner"] "msg" "(= 1 2)" "(not (= 1 2))"]
           (map #(get f %) ["test" "kind" "line" "context" "message" "expected" "actual"])))
    (is (= ["throws" "error"] (map #(get t %) ["test" "kind"])))
    (is (str/includes? (get t "actual") "Divide by zero"))
    (is (str/starts-with? (:text r) "2 failures in demo.core-test: 3 tests, 3 assertions, 1 passed, 1 failed, 1 error\nFAIL fails ("))
    (is (nat-int? (get d "ms")))))

(deftest test-runs-one-test
  (let [r (run-tests {"ns" "demo.core-test" "test" "passes"})]
    (is (= "All passed in demo.core-test: 1 test, 1 assertion\n" (:text r)))
    (is (= "ok" (get-in r [:data "status"])))
    (is (not (:error? r)))))

(deftest test-takes-a-file-path
  (let [d (:data (run-tests {"path" (.getPath (core-test-file))}))]
    (is (= "demo.core-test" (get d "ns")))
    (is (= 3 (get-in d ["counts" "tests"])))))

(deftest test-sees-an-edit
  (let [dir (:dir @test-env)
        f (io/file dir "test" "demo" "edited_test.clj")
        text (fn [n] (str "(ns demo.edited-test (:require [clojure.test :refer [deftest is]]))\n"
                          "(deftest changes (is (= 1 " n ")))\n"))
        status (fn [] (get-in (run-tests {"ns" "demo.edited-test"}) [:data "status"]))]
    (spit f (text 2))
    (is (= "failed" (status)))
    (spit f (text 1))
    (is (= "ok" (status)))))

(deftest test-forgets-renamed-and-deleted-tests
  (let [f (io/file (:dir @test-env) "test" "demo" "stale_test.clj")
        head "(ns demo.stale-test (:require [clojure.test :refer [deftest is]]))\n"
        run (fn [args] (:data (run-tests (merge {"ns" "demo.stale-test"} args))))]
    (spit f (str head "(deftest keep-me (is true))\n"
                 "(deftest old-name (is (= 1 2)))\n"
                 "(deftest deleted (is (= 1 3)))\n"))
    (is (= {"tests" 3 "assertions" 3 "pass" 1 "fail" 2 "error" 0} (get (run {}) "counts")))
    (spit f (str head "(deftest keep-me (is true))\n(deftest new-name (is (= 1 1)))\n"))
    (let [d (run {})]
      (is (= "ok" (get d "status")))
      (is (= {"tests" 2 "assertions" 2 "pass" 2 "fail" 0 "error" 0} (get d "counts"))))
    (is (= "error" (get (run {"test" "old-name"}) "status")) "the old name is gone")
    (is (= "ok" (get (run {"test" "new-name"}) "status")))
    (spit f head)
    (is (= "no-tests" (get (run {}) "status")) "a file left with no tests runs none")))

;; A test file outside the source paths, loaded with Run: its namespace has
;; no file the runtime can reload, so its tests stay and run as they are.
(deftest test-keeps-a-namespace-loaded-from-off-the-path
  (let [f (io/file (:dir @test-env) "examples" "demo" "offpath_test.clj")]
    (.mkdirs (.getParentFile f))
    (spit f (str "(ns demo.offpath-test (:require [clojure.test :refer [deftest is]]))\n"
                 "(deftest here (is true))\n"))
    ((:call (:t @test-env)) "jonquil_run_file" {"path" (.getPath f)})
    (dotimes [_ 2]
      (let [d (:data (run-tests {"ns" "demo.offpath-test"}))]
        (is (= "ok" (get d "status")))
        (is (= 1 (get-in d ["counts" "tests"])))))))

(deftest test-runs-from-a-bare-namespace
  (let [ev! (fn [code] ((:call (:t @test-env)) "jonquil_eval" {"code" code}))]
    (ev! "(in-ns 'demo.bare-scratch)")
    (try
      (is (= "ok" (get-in (run-tests {"ns" "demo.core-test" "test" "passes"}) [:data "status"])))
      (finally (ev! "(clojure.core/in-ns 'user)")))))

(deftest test-no-such-test
  (let [r (run-tests {"ns" "demo.core-test" "test" "nope"})]
    (is (:error? r))
    (is (= "error" (get-in r [:data "status"])))
    (is (= "No test named nope in demo.core-test.\n" (:text r)))))

(deftest test-no-tests
  (let [r (run-tests {"ns" "demo.empty-test"})]
    (is (:error? r))
    (is (= "no-tests" (get-in r [:data "status"])))))

;; Jolt's (require .. :reload) leaves a namespace that has no file as it
;; is, so tests defined only in the session run. JVM Clojure throws there.
(deftest test-session-only-namespace-runs-as-it-is
  ((:call (:t @test-env)) "jonquil_eval"
                          {"code" "(ns demo.only-here (:require [clojure.test :refer [deftest is]])) (deftest t (is true)) (in-ns 'user)"})
  (let [r (run-tests {"ns" "demo.only-here"})]
    (is (= "ok" (get-in r [:data "status"])))
    (is (= 1 (get-in r [:data "counts" "tests"])))))

(deftest test-missing-namespace-errors
  (let [r (run-tests {"ns" "demo.nowhere-test"})]
    (is (:error? r))
    (is (= "error" (get-in r [:data "status"])))
    (is (= "demo.nowhere-test" (get-in r [:data "ns"])))
    (is (not (contains? (:data r) "value")))
    (is (str/includes? (get-in r [:data "error" "message"]) "nowhere_test"))))

(deftest test-needs-ns-or-file
  (is (thrown-with-msg? Exception #"Give ns, or the path of a test file" (run-tests {})))
  (is (thrown-with-msg? Exception #"Give ns, or the path of a test file"
                        (run-tests {"path" (:dir @test-env)})))
  (let [f (io/file (:dir @test-env) "notes.clj")]
    (spit f "(+ 1 2)\n")
    (is (thrown-with-msg? Exception #"No ns form in" (run-tests {"path" (.getPath f)}))))
  (is (thrown-with-msg? Exception #"Not a namespace name" (run-tests {"ns" "a) (b"}))))

(deftest test-unsupported-dialect
  (let [dir (temp-dirs/temp-dir! "jonquil-mcp-testtool-")
        cache (atom {})
        t (tools/make-tools {:dir dir :cache cache
                             :settings-path (str (io/file dir "settings.edn"))})
        _ (spit (io/file dir ".jonquil.edn") "{:dialect :cljs}")
        r ((:call t) "jonquil_test" {"ns" "demo.core-test"})]
    (is (:error? r))
    (is (= {"status" "unsupported"} (:data r)))
    (is (str/starts-with? (:text r) "jonquil_test runs Jolt and JVM Clojure tests for now. This project is "))
    (is (= {} @cache) "no runtime was made")))

(deftest test-timeout
  (let [r (run-tests {"ns" "demo.loop-test" "timeout_ms" 300})]
    (is (:error? r))
    (is (= "timeout" (get-in r [:data "status"])))
    (is (= "demo.loop-test" (get-in r [:data "ns"])))))

(deftest test-output-is-capped
  (let [r (run-tests {"ns" "demo.noisy-test" "max_output_chars" 25})]
    (is (= (str "; 975 earlier characters of output dropped\n"
                "All passed in demo.noisy-test: 1 test, 1 assertion\n"
                "5678901234567890123456789")
           (:text r)))
    (is (= 975 (get-in r [:data "dropped_chars"])))
    (is (= 1 (get-in r [:data "counts" "pass"])))))

(deftest test-infinite-actual-returns
  (let [d (:data (run-tests {"ns" "demo.lazy-test" "timeout_ms" 5000}))
        actual (get-in d ["failures" 0 "actual"])]
    (is (= "failed" (get d "status")))
    (is (str/starts-with? actual "(not (= 1 (0 1 2"))
    (is (<= (count actual) 2003))))

(deftest test-throw-outside-is
  (let [d (:data (run-tests {"ns" "demo.outside-test"}))
        [f] (get d "failures")]
    (is (= {"tests" 1 "assertions" 1 "pass" 0 "fail" 0 "error" 1} (get d "counts")))
    (is (= 1 (count (get d "failures"))))
    (is (= ["outside" "error" 2] (map #(get f %) ["test" "kind" "line"])))
    (is (str/includes? (get f "actual") "boom"))))

(deftest test-leaves-the-repl-alone
  (let [ev! (fn [code] (:text ((:call (:t @test-env)) "jonquil_eval" {"code" code})))]
    (ev! "42")
    (run-tests {"ns" "demo.core-test" "test" "passes"})
    (is (= "=> 42" (ev! "*1")))))

;; --- the describe tools ------------------------------------------------------

(deftest describe-result-passes-errors
  (let [r {:text "Timed out after 5 ms." :error? true
           :data {"status" "timeout" "output" "" "value" "x"}}]
    (is (= (update r :data dissoc "value")
           (tools/describe-result r (fn [_] (throw (ex-info "not called" {}))))))))

(deftest describe-result-unreadable
  (let [r (tools/describe-result {:text "=> 3" :error? false :data {"status" "ok" "value" "3"}}
                                 identity)]
    (is (:error? r))
    (is (= "error" (get-in r [:data "status"])))
    (is (str/starts-with? (:text r) "The query returned something unreadable."))))

(deftest describe-result-reads-the-value
  (let [r (tools/describe-result {:text "" :error? false
                                  :data {"status" "ok" "value" (pr-str (pr-str {:vars []}))}}
                                 (fn [v] {:text (str (count (:vars v))) :error? false :data {"status" "ok"}}))]
    (is (= {:text "0" :error? false :data {"status" "ok"}} r))))

(deftest describe-unsupported-dialect
  (let [dir (temp-dirs/temp-dir! "jonquil-mcp-describe-")
        cache (atom {})
        t (tools/make-tools {:dir dir :cache cache
                             :settings-path (str (io/file dir "settings.edn"))})]
    (spit (io/file dir ".jonquil.edn") "{:dialect :cljs}")
    (doseq [[tname args] [["jonquil_namespaces" {}] ["jonquil_vars" {"ns" "a.b"}]
                          ["jonquil_apropos" {"query" "x"}]]]
      (let [r ((:call t) tname args)]
        (is (:error? r) tname)
        (is (= {"status" "unsupported"} (:data r)) tname)
        (is (str/starts-with? (:text r) (str tname " answers for Jolt and JVM Clojure for now. This project is ")) tname)))
    (is (= {} @cache) "no runtime was made")))

(deftest describe-tools-end-to-end
  (let [f (io/file (dir) "src" "uf4" "described.clj")]
    (io/make-parents f)
    (spit f (str "(ns uf4.described)\n"
                 "(defn parse-needle \"Splits one line.\\nMore.\" [s] s)\n"
                 "(defn- hidden [] 1)\n"))
    (is (false? (:error? (call "jonquil_run_file" {"path" (.getPath f)}))))
    (call "jonquil_eval" {"code" ":before"})
    (let [r (call "jonquil_vars" {"ns" "uf4.described"})
          row (first (get-in r [:data "vars"]))]
      (is (false? (:error? r)))
      (is (= "uf4.described" (get-in r [:data "ns"])))
      (is (= ["hidden" "parse-needle"] (map #(get % "name") (get-in r [:data "vars"]))))
      (is (= "src/uf4/described.clj" (get row "file")))
      (is (number? (get row "line"))))
    (let [r (call "jonquil_namespaces" {})
          own (filter #(get % "own") (get-in r [:data "namespaces"]))]
      (is (some #(= "uf4.described" (get % "name")) own)))
    (let [r (call "jonquil_apropos" {"query" "PARSE-NEEDLE"})]
      (is (= [["uf4.described" "parse-needle"]]
             (map (juxt #(get % "ns") #(get % "name")) (get-in r [:data "matches"])))))
    (is (= "=> :before" (:text (call "jonquil_eval" {"code" "*1"}))) "the queries left *1 alone")
    (is (:error? (call "jonquil_vars" {"ns" "uf4.never-loaded"})))
    (is (thrown-with-msg? Exception #"Missing required argument: query"
                          (call "jonquil_apropos" {})))))

(deftest describe-request-own-file-with-a-second-copy
  (let [{:keys [answer]} (tools/describe-request "jonquil_namespaces" {}
                                                 {:root "/p" :files (delay ["/p/src/demo/core.clj" "/p/out/demo/core.clj"])})]
    (is (= [true] (map #(get % "own")
                       (get-in (answer {:namespaces [{:name "demo.core" :file "demo/core.clj" :vars 1}] :dropped 0})
                               [:data "namespaces"]))))))

(deftest describe-request-hint-is-the-servers
  (let [{:keys [answer]} (tools/describe-request "jonquil_vars" {"ns" "a.b"}
                                                 {:root "/p" :files (delay []) :run-hint "jonquil_run"})]
    (is (str/includes? (:text (answer {:found? false})) "(jonquil_run)"))))

;; --- the last error's frames (UF5) -------------------------------------------

(defn- fresh-tools
  "A tool table over a new in-process project of its own, so its last error
  is only what the test makes. cache, when given, is the evaluator cache."
  ([] (fresh-tools nil))
  ([cache]
   (let [d (temp-dirs/temp-dir! "jonquil-mcp-frames-")]
     (spit (io/file d "deps.edn") "{}")
     (spit (io/file d ".jonquil.edn") "{:runtime :in-process}")
     {:dir d
      :key (dialect/selection-key (ft/project-selection d nil))
      :call (:call (tools/make-tools (cond-> {:dir d :grace-ms 2000 :settings-path (str (io/file d "s.edn"))}
                                       cache (assoc :cache cache))))})))

(def ^:private fixture-code "(defn uf5-inner [x] (let [y 0] (/ x y)))")

(defn- fail! [c] (c "jonquil_eval" {"code" fixture-code}) (c "jonquil_eval" {"code" "(uf5-inner 7)"}))

(defn- frames-of [c] (c "jonquil_frames" {}))

(defn- frame-eval [c code id & [i extra]]
  (c "jonquil_eval" (merge {"code" code "frame" {"index" (or i 0) "error_id" id}} extra)))

(defmacro ^:private with-debug-mode [& body]
  `(do (debugger/set-debug-mode! true)
       (try ~@body (finally (debugger/set-debug-mode! false)))))

(deftest frames-after-an-error
  (let [{c :call} (fresh-tools)
        _ (fail! c)
        r (frames-of c)]
    (is (= "ok" (get-in r [:data "status"])) (:text r))
    (is (string? (get-in r [:data "error_id"])))
    (is (str/includes? (get-in r [:data "frames" 0 "fn"]) "uf5-inner"))))

(deftest frame-eval-sees-locals
  (with-debug-mode
    (let [{c :call} (fresh-tools)
          _ (fail! c)
          id (get-in (frames-of c) [:data "error_id"])
          r (frame-eval c "x" id)]
      (is (= "ok" (get-in r [:data "status"])) (:text r))
      (is (= "7" (get-in r [:data "value"]))))))

(deftest frame-eval-after-a-newer-error-is-stale
  (let [{c :call} (fresh-tools)
        _ (fail! c)
        id (get-in (frames-of c) [:data "error_id"])
        _ (c "jonquil_eval" {"code" "(throw (ex-info \"newer\" {}))"})
        r (frame-eval c "1" id)]
    (is (:error? r))
    (is (= "stale" (get-in r [:data "status"])))))

(deftest frame-index-past-the-end
  (let [{c :call} (fresh-tools)
        _ (fail! c)
        id (get-in (frames-of c) [:data "error_id"])
        r (frame-eval c "1" id 999)]
    (is (:error? r))
    (is (= "error" (get-in r [:data "status"])))
    (is (seq (get-in r [:data "error" "message"])))))

(deftest frame-eval-timeout-interrupts
  (let [{c :call} (fresh-tools)
        _ (fail! c)
        id (get-in (frames-of c) [:data "error_id"])
        r (frame-eval c "(loop [] (recur))" id 0 {"timeout_ms" 300})]
    (is (= "timeout" (get-in r [:data "status"])) (:text r))
    (is (= "Timed out after 300 ms; interrupted." (:text r)))
    (is (= "=> 3" (:text (c "jonquil_eval" {"code" "(+ 1 2)"}))))))

(deftest frame-calls-leave-last-error-and-star-1
  (let [{c :call} (fresh-tools)
        _ (fail! c)
        _ (c "jonquil_eval" {"code" ":marker"})
        id (get-in (frames-of c) [:data "error_id"])
        r (frame-eval c "(/ 1 0)" id)]
    (is (= "error" (get-in r [:data "status"])))
    (is (= id (get-in (frames-of c) [:data "error_id"])) "the frame eval's error didn't become the last error")
    (is (= "=> :marker" (:text (c "jonquil_eval" {"code" "*1"}))))))

(deftest no-error-yet
  (let [{c :call} (fresh-tools)
        r (frames-of c)]
    (is (= {"status" "no-error"} (:data r)))
    (is (= {"status" "no-error"} (:data (frame-eval c "1" "rt:1"))) "a frame eval with no error answers the same")))

(defn- fake-ev
  "A fake evaluator: evaluating? as given, Frames when frames? (never
  called back)."
  [evaluating? frames?]
  (let [base {:evaluating? evaluating?}]
    (if frames?
      #_{:clj-kondo/ignore [:missing-protocol-method]}
      (reify ev/Evaluator
        (evaluating? [_] (:evaluating? base))
        (set-mode! [_ _] nil)
        ev/Frames
        (error-frames! [_ _] nil)
        (eval-in-frame! [_ _ _] nil))
      #_{:clj-kondo/ignore [:missing-protocol-method]}
      (reify ev/Evaluator
        (evaluating? [_] (:evaluating? base))
        (set-mode! [_ _] nil)))))

(deftest frames-busy-and-unsupported
  (let [cache (atom {})
        {c :call k :key} (fresh-tools cache)]
    (swap! cache assoc k (fake-ev true true))
    (is (= {"status" "busy"} (:data (frames-of c))))
    (is (= {"status" "busy"} (:data (frame-eval c "1" "rt:1"))))
    (swap! cache assoc k (fake-ev false false))
    (is (= {"status" "unsupported"} (:data (frames-of c))))
    (is (= {"status" "unsupported"} (:data (frame-eval c "1" "rt:1"))))))

(deftest frame-index-past-the-listed-frames
  (testing "the index just past the last listed frame"
    (let [{c :call} (fresh-tools)
          _ (fail! c)
          r (frames-of c)
          n (count (get-in r [:data "frames"]))
          e (frame-eval c "1" (get-in r [:data "error_id"]) n)]
      (is (= "error" (get-in e [:data "status"])) (:text e))))
  (testing "index 0 after a top-level error, which lists no frames"
    (let [{c :call} (fresh-tools)
          _ (c "jonquil_eval" {"code" "(/ 1 0)"})
          r (frames-of c)
          e (frame-eval c "1" (get-in r [:data "error_id"]) 0)]
      (is (= "no-frames" (get-in r [:data "status"])))
      (is (= "error" (get-in e [:data "status"])) (:text e)))))

(deftest frame-eval-timeout-leaves-other-evals-alone
  (let [{c :call} (fresh-tools)
        _ (fail! c)
        id (get-in (frames-of c) [:data "error_id"])
        stuck (future (frame-eval c "(loop [] (recur))" id 0 {"timeout_ms" 1500}))
        _ (Thread/sleep 300)
        person (future (c "jonquil_eval" {"code" "(do (Thread/sleep 2500) :person-done)"}))]
    (is (= "Timed out after 1500 ms; interrupted." (:text @stuck)))
    (is (= "=> :person-done" (:text @person)) "the timeout stopped only the frame evaluation")))

;; --- UF6: jonquil_changed and jonquil_run_changed ---------------------------

(def ^:private uf6-text "(ns demo.uf6)\n(defn f [] 1)\n(defn k [] :same)\n")

(defn- changed-env
  "A fresh project with src/demo/uf6.clj and src/demo/other.clj, and its own
  evaluator cache."
  []
  (let [dir (temp-dirs/temp-dir! "jonquil-mcp-changed-")
        cache (atom {})]
    (spit (io/file dir "deps.edn") "{}")
    (spit (io/file dir ".jonquil.edn") "{:runtime :in-process}")
    (io/make-parents (io/file dir "src/demo/uf6.clj"))
    (spit (io/file dir "src/demo/uf6.clj") uf6-text)
    (spit (io/file dir "src/demo/other.clj") "(ns demo.other)\n(defn f [] :other)\n")
    {:dir dir :cache cache
     :call (:call (tools/make-tools {:dir dir :cache cache
                                     :settings-path (str (io/file dir "settings.edn"))}))}))

(defn- file-of [{:keys [dir]} rel] (str (io/file dir rel)))
(defn- status [r] (get-in r [:data "status"]))

(deftest changed-never-ran
  (let [{:keys [call] :as e} (changed-env)
        r (call "jonquil_changed" {"path" (file-of e "src/demo/uf6.clj")})]
    (is (= "never-ran" (status r)))
    (is (false? (:error? r)))
    (is (= "Run the file once first (jonquil_run_file)." (:text r)))
    (is (= "never-ran" (status (call "jonquil_run_changed" {"path" (file-of e "src/demo/uf6.clj")}))))))

(deftest changed-after-edit
  (let [{:keys [call] :as e} (changed-env)
        p (file-of e "src/demo/uf6.clj")]
    (is (= "ok" (status (call "jonquil_run_file" {"path" p}))))
    (is (= "no-changes" (status (call "jonquil_changed" {"path" p}))))
    (spit p (str/replace uf6-text "(defn f [] 1)" "(defn f [] 2)"))
    (is (= [{"name" "f" "line" 2 "end_line" 2 "text" "(defn f [] 2)" "before" "(defn f [] 1)"}]
           (get-in (call "jonquil_changed" {"path" p}) [:data "forms"])))))

(deftest changed-reads-disk-each-call
  (let [{:keys [call] :as e} (changed-env)
        p (file-of e "src/demo/uf6.clj")]
    (call "jonquil_run_file" {"path" p})
    (spit p (str uf6-text "(defn g [] 3)\n"))
    (is (= ["g"] (map #(get % "name") (get-in (call "jonquil_changed" {"path" p}) [:data "forms"]))))
    (spit p (str uf6-text "(defn h [] 4)\n"))
    (is (= ["h"] (map #(get % "name") (get-in (call "jonquil_changed" {"path" p}) [:data "forms"]))))))

(deftest run-changed-then-no-changes
  (let [{:keys [call] :as e} (changed-env)
        p (file-of e "src/demo/uf6.clj")]
    (call "jonquil_run_file" {"path" p})
    (spit p (str/replace uf6-text "(defn f [] 1)" "(defn f [] 2)"))
    (let [r (call "jonquil_run_changed" {"path" p})]
      (is (= "ok" (status r)))
      (is (str/starts-with? (:text r) "; Running 1 changed form\n")))
    (is (= "no-changes" (status (call "jonquil_changed" {"path" p}))))
    (let [r (call "jonquil_run_changed" {"path" p})]
      (is (= "no-changes" (status r)))
      (is (false? (:error? r))))
    (is (= "2" (get-in (call "jonquil_eval" {"code" "(demo.uf6/f)" "path" p}) [:data "value"])))))

(deftest run-changed-uses-the-files-namespace
  (let [{:keys [call] :as e} (changed-env)
        p (file-of e "src/demo/uf6.clj")]
    (call "jonquil_run_file" {"path" p})
    (call "jonquil_run_file" {"path" (file-of e "src/demo/other.clj")})
    (spit p (str uf6-text "(defn only-here [] :uf6)\n"))
    (is (= "ok" (status (call "jonquil_run_changed" {"path" p}))))
    (is (= "[true false :other]"
           (get-in (call "jonquil_eval" {"code" "[(some? (resolve 'demo.uf6/only-here)) (some? (resolve 'demo.other/only-here)) (demo.other/f)]"
                                         "path" p})
                   [:data "value"])))))

(deftest failed-run-keeps-record
  (let [{:keys [call] :as e} (changed-env)
        p (file-of e "src/demo/uf6.clj")]
    (call "jonquil_run_file" {"path" p})
    (spit p (str uf6-text "(defn g [] 3)\n(throw (ex-info \"boom\" {}))\n"))
    (is (= "error" (status (call "jonquil_run_file" {"path" p}))))
    (is (= ["g" nil] (map #(get % "name") (get-in (call "jonquil_changed" {"path" p}) [:data "forms"])))
        "the failed run left the record as it was")
    (is (= "error" (status (call "jonquil_run_changed" {"path" p}))))
    (is (= ["g" nil] (map #(get % "name") (get-in (call "jonquil_changed" {"path" p}) [:data "forms"])))
        "so did the failed run_changed")))

(deftest evicted-evaluator-is-never-ran
  (let [{:keys [call cache] :as e} (changed-env)
        p (file-of e "src/demo/uf6.clj")]
    (call "jonquil_run_file" {"path" p})
    (reset! cache {})
    (is (= "never-ran" (status (call "jonquil_changed" {"path" p}))))))

(deftest changed-missing-file
  (let [{:keys [call] :as e} (changed-env)]
    (is (thrown-with-msg? Exception #"No such file" (call "jonquil_changed" {"path" (file-of e "nope.clj")})))
    (is (thrown-with-msg? Exception #"Not a file" (call "jonquil_run_changed" {"path" (file-of e "src")})))))

(deftest run-changed-prefix-only-when-it-ran
  ;; review #5: a timeout ran nothing to the end, so no "; Running" line
  (let [{:keys [call] :as e} (changed-env)
        p (file-of e "src/demo/uf6.clj")]
    (call "jonquil_run_file" {"path" p})
    (spit p (str uf6-text "(loop [] (recur))\n"))
    (let [r (call "jonquil_run_changed" {"path" p "timeout_ms" 300})]
      (is (= "timeout" (status r)))
      (is (not (str/starts-with? (:text r) "; Running"))))))

;; --- UF7: jonquil_world_save and jonquil_world_restore ------------------------

(defn- world-env []
  (let [dir (temp-dirs/temp-dir! "jonquil-mcp-world-")
        settings (str (io/file (temp-dirs/temp-dir! "jonquil-mcp-world-settings-") "settings.edn"))]
    (spit (io/file dir "deps.edn") "{}")
    (spit (io/file dir ".jonquil.edn") "{:runtime :in-process}")
    {:dir (str dir) :settings settings
     :call (:call (tools/make-tools {:dir (str dir) :settings-path settings}))}))

(defn- value [r] (get-in r [:data "value"]))

(deftest world-save-then-restore
  (let [{:keys [call]} (world-env)]
    (is (= "no-world" (status (call "jonquil_world_restore" {}))))
    (call "jonquil_eval" {"code" "(def uf7-data (atom [1 2]))"})
    (let [s (call "jonquil_world_save" {})
          id (get-in s [:data "id"])]
      (is (= "ok" (status s)))
      (is (string? id))
      (call "jonquil_eval" {"code" "(reset! uf7-data :broken)"})
      (let [r (call "jonquil_world_restore" {})]
        (is (= "ok" (status r)))
        (is (= "[1 2]" (value (call "jonquil_eval" {"code" "@uf7-data"}))))
        (testing "undo_id brings back what was there before the restore"
          (is (= "ok" (status (call "jonquil_world_restore" {"id" (get-in r [:data "undo_id"])}))))
          (is (= ":broken" (value (call "jonquil_eval" {"code" "@uf7-data"})))))
        (testing "an id from jonquil_world_save"
          (is (= "ok" (status (call "jonquil_world_restore" {"id" id}))))
          (is (= "[1 2]" (value (call "jonquil_eval" {"code" "@uf7-data"})))))))))

(deftest world-restore-never-a-persons-save
  (let [{:keys [call dir settings]} (world-env)
        wdir (jonquil.world/world-dir settings dir)
        person (jonquil.world/entry-path wdir 1000)]
    (io/make-parents (io/file person))
    (spit person "w")
    (jonquil.world/record! person {:at 1000 :kind :save :saved 1 :placeholders 0})
    (is (= "no-world" (status (call "jonquil_world_restore" {}))) "the person's newest isn't the agent's")
    (let [r (call "jonquil_world_restore" {"id" (jonquil.world/entry-id {:path person})})]
      (is (= "unknown-id" (status r)))
      (is (true? (:error? r))))))

(deftest world-unsupported-dialect
  (let [dir (temp-dirs/temp-dir! "jonquil-mcp-world-clj-")
        call (:call (tools/make-tools {:dir (str dir) :settings-path (str (io/file dir "settings.edn"))}))]
    (spit (io/file dir ".jonquil.edn") "{:dialect :clj}")
    (is (= "unsupported" (status (call "jonquil_world_save" {}))))
    (is (= "unsupported" (status (call "jonquil_world_restore" {}))))))

(deftest world-folder-is-the-windows
  ;; review #1: a folder with no project marker, and a subfolder, use the
  ;; folder a window opened on them would use
  (let [plain (temp-dirs/temp-dir! "jonquil-mcp-world-plain-")
        settings (str (io/file (temp-dirs/temp-dir! "jonquil-mcp-world-s-") "settings.edn"))
        call (:call (tools/make-tools {:dir (str plain) :settings-path settings}))]
    (spit (io/file plain ".jonquil.edn") "{:runtime :in-process}")
    (call "jonquil_eval" {"code" "(def uf7-plain 1)"})
    (is (= "ok" (status (call "jonquil_world_save" {}))))
    (is (= 1 (count (jonquil.world/entries (jonquil.world/world-dir settings (ft/root-for {:dir (str plain)})))))
        "the window's folder for that directory, not the shared no-folder one")))
