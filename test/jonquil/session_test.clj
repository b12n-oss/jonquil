(ns jonquil.session-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [jonquil.breakpoints :as bp]
            [jonquil.clj :as clj]
            [jonquil.debugger :as debugger]
            [jonquil.eval :as eval]
            [jonquil.evaluator :as ev]
            [jonquil.fibers-rt]
            [jonquil.session :as session]
            [jonquil.source :as source]
            [temp-dirs]))

(use-fixtures :once temp-dirs/fixture)

(defn- run
  ([f s code] (run f s code {}))
  ([f s code opts]
   (let [done (promise)]
     (f s code (assoc opts :on-complete (fn [r] (deliver done r))))
     (deref done 5000 :timeout))))

(defn- run-sync [s code] (run session/run-definitions! s code))
(defn- repl-sync [s code] (run session/submit-repl! s code))

(defn- inspect-sync [s op args]
  (let [p (promise)]
    (ev/inspect! s op args (fn [r] (deliver p r)))
    (deref p 2000 :timeout)))

(deftest namespaces-created-test
  (is (= #{'b} (session/namespaces-created ['a] ['a 'b 'lib] ['lib])))
  (is (= #{} (session/namespaces-created ['a] ['a] []))))

(deftest reset-mode-test
  (let [s (session/make-session)]
    (is (= :hi (:value (run session/run-definitions! s "(defn greet [] :hi) (greet)"))))
    (testing "a namespace the program created, and one a REPL entry created"
      (run session/run-definitions! s "(ns scratch.p2a) (def q 1)")
      (run session/submit-repl! s "(ns scratch.p2r) (def y 1)")
      (is (some? (find-ns 'scratch.p2a)))
      (is (some? (find-ns 'scratch.p2r))))
    (testing "Run resets: user's greet and both created namespaces are gone"
      (let [r (run session/run-definitions! s "(greet)")]
        (is (= :error (:status r))))
      (is (nil? (find-ns 'scratch.p2a)))
      (is (nil? (find-ns 'scratch.p2r))))
    (testing "user exists again as soon as run-definitions! returns"
      (session/run-definitions! s "(+ 1 2)")
      (is (some? (find-ns 'user))))))

(deftest library-survives-reset-test
  (let [s (session/make-session)]
    (run session/run-definitions! s "(require 'clojure.data) :loaded")
    (let [r (run session/run-definitions! s "(clojure.data/diff [1 2] [1 3])")]
      (is (= :ok (:status r)))
      (is (= "[[nil 2] [nil 3] [1]]" (:printed r))))))

(deftest accumulate-mode-test
  (let [s (session/make-session)]
    (session/set-mode! s :accumulate)
    (run session/run-definitions! s "(defn greet [] :hi)")
    (is (= :hi (:value (run session/run-definitions! s "(greet)"))))))

(deftest repl-follows-run-test
  (let [s (session/make-session)]
    (run session/run-definitions! s "(def x 41)")
    (is (= 42 (:value (run session/submit-repl! s "(inc x)"))))
    (is (= ["(inc x)"] (:items @(:history (:ctx s)))))
    (testing "the prompt follows an (ns ...) the Run ends in"
      (run session/run-definitions! s "(ns scratch.p2p) (def z 7)")
      (is (= 7 (:value (run session/submit-repl! s "z")))))))

(deftest run-while-running-resets-nothing-test
  (let [s (session/make-session)
        done (promise)]
    (session/run-definitions! s "(def k 1) (Thread/sleep 400) k"
                              {:on-complete (fn [r] (deliver done r))})
    (Thread/sleep 50)
    (is (string? (session/run-definitions! s "(+ 1 2)")))
    (testing "the refused Run did not remove user under the running program"
      (let [r (deref done 3000 :timeout)]
        (is (= :ok (:status r)))
        (is (= 1 (:value r)))))))

(deftest owner-reset-keeps-other-owners-test
  (let [s (session/make-session)]
    (run session/run-definitions! s "(ns tabs.a) (defn hello [] :hi)" {:owner 1})
    (run session/run-definitions! s "(ns tabs.b) (def x 1)" {:owner 2})
    (is (= #{'tabs.a} (get (:created @(:state s)) 1)))
    (is (= #{'tabs.b} (get (:created @(:state s)) 2)))
    (testing "a reset Run for owner 2 leaves owner 1's namespace"
      (run session/run-definitions! s "(ns tabs.b) (def x 2)" {:owner 2})
      (is (some? (find-ns 'tabs.a)))
      (is (= :hi (:value (run session/submit-repl! s "(tabs.a/hello)")))))
    (testing "owner 1's own Run removes and recreates tabs.a"
      (run session/run-definitions! s "(ns tabs.a) (def only 1)" {:owner 1})
      (is (nil? (ns-resolve 'tabs.a 'hello))))))

(deftest run-without-reset-keeps-repl-defs-test
  (let [s (session/make-session)]
    (run session/submit-repl! s "(def kept 1)")
    (run session/run-definitions! s "(def other 2)" {:reset? false :owner :repl})
    (is (some? (ns-resolve 'user 'kept)))
    (is (some? (ns-resolve 'user 'other)))))

(deftest owner-repl-namespaces-go-with-any-run-test
  (let [s (session/make-session)]
    (run session/submit-repl! s "(create-ns 'tabs.scratch)")
    (is (= #{'tabs.scratch} (get (:created @(:state s)) :repl)))
    (run session/run-definitions! s "(+ 1 2)" {:owner 7})
    (is (nil? (find-ns 'tabs.scratch)))))

(deftest owner-run-while-running-test
  (let [s (session/make-session)
        done (promise)]
    (run session/run-definitions! s "(ns tabs.keep) (def v 1)" {:owner 1})
    (session/run-definitions! s "(Thread/sleep 400) :done"
                              {:owner 2 :on-complete (fn [r] (deliver done r))})
    (Thread/sleep 50)
    (is (string? (session/run-definitions! s "(+ 1 2)" {:owner 1})))
    (deref done 3000 :timeout)
    (is (some? (find-ns 'tabs.keep)) "the refused Run removed nothing")))

(deftest release-owner-test
  ;; a closed tab's namespaces would otherwise be
  ;; owned by nobody that ever Runs again, so a reopened file kept stale defs.
  (let [s (session/make-session)]
    (run session/run-definitions! s "(ns orphan.b) (defn old-fn [] 1)" {:owner 2})
    (ev/release-owner! s 2)
    (is (= #{'orphan.b} (get (:created @(:state s)) :repl)))
    (is (nil? (get (:created @(:state s)) 2)))
    (run session/run-definitions! s "(ns orphan.b) (def x 1)" {:owner 3})
    (is (nil? (ns-resolve 'orphan.b 'old-fn)))))

(deftest last-value-test
  (let [s (session/make-session)]
    (run-sync s "{:a [1 2]}")
    (is (= "PersistentArrayMap · 1 items" (:info (inspect-sync s :start {:rows 10 :cols 40}))))
    (repl-sync s "(throw (ex-info \"no\" {}))")
    (is (= "PersistentArrayMap · 1 items" (:info (inspect-sync s :start {:rows 10 :cols 40})))
        "an error leaves the last value")
    (repl-sync s "[7 8 9]")
    (is (= "*1 / 1" (:path (do (inspect-sync s :start {:rows 10 :cols 40})
                               (inspect-sync s :in {:idx 1})))))))

(deftest inspect-def-test
  (let [s (session/make-session)]
    (repl-sync s "(ns scratch.inspect)")
    (repl-sync s "{:k 42}")
    (inspect-sync s :start {:rows 10 :cols 40})
    (inspect-sync s :in {:idx 0})
    (is (= "#'scratch.inspect/answer" (:defd (inspect-sync s :def {:name "answer"}))))
    (is (= 42 @(ns-resolve 'scratch.inspect 'answer)))))

(deftest inspect-throw-test
  ;; a value whose datafy throws answers with a :note, and
  ;; on-view still fires exactly once.
  (let [s (session/make-session) calls (atom 0) p (promise)]
    (repl-sync s "(reify clojure.core.protocols/Datafiable (datafy [_] (throw (ex-info \"boom\" {}))))")
    (ev/inspect! s :start {:rows 10 :cols 40} (fn [r] (swap! calls inc) (deliver p r)))
    (is (= "boom" (:note (deref p 2000 :timeout))))
    (Thread/sleep 100)
    (is (= 1 @calls))))

(deftest inspect-outer-catch-test
  ;; A def whose prompt namespace no longer exists fails before run-op: the
  ;; outer catch answers {:error ...} with a non-nil message, exactly once.
  (let [s (session/make-session)]
    (swap! (:state s) assoc :prompt-ns 'jonquil.no-such-ns-for-inspect)
    (let [r (inspect-sync s :def {:name "x"})]
      (is (string? (:error r))))))

(defn- saved! [rel text]
  (let [f (io/file (temp-dirs/temp-dir! "jonquil-runfile-") rel)]
    (.mkdirs (.getParentFile f))
    (spit f text)
    (.getCanonicalPath f)))

;; Jolt from v0.8.32 on gives a var evaluated with no source path the :file
;; "NO_SOURCE_FILE", as the JVM does; earlier ones give it none. Both mean
;; no file here.
(defn- var-meta [sym]
  (let [m (select-keys (meta (resolve sym)) [:file :line])]
    (if (= "NO_SOURCE_FILE" (:file m)) (dissoc m :file) m)))

(deftest a-run-of-a-saved-file-gives-its-vars-the-file-test
  ;; Before, a Run's vars had a line and no file (load-string), so F12 from
  ;; another tab showed the docs instead of jumping.
  (let [text "(ns runfile.a)\n\n(defn helper\n  \"Helps.\"\n  [x]\n  (inc x))\n\n(def answer 42)\n"
        path (saved! "runfile/a.clj" text)
        s (session/make-session)]
    (try
      (is (= :ok (:status (run session/run-definitions! s text {:path path}))))
      (is (= {:file path :line 3} (var-meta 'runfile.a/helper)))
      (is (= {:file path :line 8} (var-meta 'runfile.a/answer)))
      (testing "a lookup from another tab's text finds the file, and the source panel can open it"
        (let [d (ev/lookup s "runfile.a/helper" "(runfile.a/helper 1)" 3)]
          (is (= path (:file d)))
          (is (= {:path path :line 3} (select-keys (source/location d {}) [:path :line])))))
      (finally (remove-ns 'runfile.a)))))

(deftest a-run-of-a-saved-file-is-evaluated-as-that-file-test
  ;; on a Jolt whose eval-string takes a source path (jolt-lang/jolt#1476)
  ;; the Run passes it, as a load of the file would: *file* is the path
  (if (eval/source-path?)
    (let [text "(ns runfile.c)\n\n(def seen *file*)\n"
          path (saved! "runfile/c.clj" text)
          s (session/make-session)]
      (try
        (is (= :ok (:status (run session/run-definitions! s text {:path path}))))
        (is (= path @(resolve 'runfile.c/seen)))
        (is (= {:file path :line 3} (var-meta 'runfile.c/seen)))
        (finally (remove-ns 'runfile.c))))
    (println "SKIP a-run-of-a-saved-file-is-evaluated-as-that-file-test: this Jolt's eval-string takes no source path")))

(deftest no-saved-file-no-file-test
  (let [s (session/make-session)]
    (try
      (testing "an untitled buffer"
        (run session/run-definitions! s "(ns runfile.b) (defn f [] 1)")
        (is (nil? (:file (var-meta 'runfile.b/f)))))
      (testing "a path that isn't on disk (never saved)"
        (run session/run-definitions! s "(ns runfile.b) (defn f [] 1)" {:path "/no/such/dir/b.clj"})
        (is (nil? (:file (var-meta 'runfile.b/f)))))
      (finally (remove-ns 'runfile.b)))))

(deftest unsaved-edits-are-not-the-file-test
  ;; Run sends the buffer's text; when that isn't what's on disk the vars'
  ;; lines would point into the wrong text there.
  (let [path (saved! "runfile/d.clj" "(ns runfile.d)\n(defn f [] 1)\n")
        s (session/make-session)]
    (try
      (run session/run-definitions! s "(ns runfile.d)\n\n(defn f [] 1)\n" {:path path})
      (is (= {:line 3} (var-meta 'runfile.d/f)) "no file: the buffer has an edit the file doesn't")
      (run session/run-definitions! s "(ns runfile.d)\n(defn f [] 1)\n" {:path path})
      (is (= {:file path :line 2} (var-meta 'runfile.d/f)) "saved again, marked")
      (finally (remove-ns 'runfile.d)))))

(deftest only-what-the-run-defined-is-marked-test
  (let [path (saved! "runfile/c.clj" "(ns runfile.c)\n(defn from-run [] 2)\n")
        s (session/make-session)]
    (session/set-mode! s :accumulate)
    (try
      (run session/submit-repl! s "(ns runfile.c) (defn from-repl [] 1)")
      (run session/run-definitions! s "(ns runfile.c)\n(defn from-run [] 2)\n" {:path path})
      (is (= {:file path :line 2} (var-meta 'runfile.c/from-run)))
      (is (nil? (:file (var-meta 'runfile.c/from-repl))) "a REPL entry's var isn't the file's")
      (testing "a second Run redefines, and the var is marked again at its new line"
        (spit path "(ns runfile.c)\n\n\n(defn from-run [] 3)\n")
        (run session/run-definitions! s "(ns runfile.c)\n\n\n(defn from-run [] 3)\n" {:path path})
        (is (= {:file path :line 4} (var-meta 'runfile.c/from-run))))
      (finally (remove-ns 'runfile.c)))))

(deftest quiet-eval-keeps-history-test
  ;; a :quiet eval leaves the REPL as it was
  (let [s (session/make-session)
        quiet (fn [code] (run ev/eval! s code {:quiet "T"}))]
    (doseq [c ["1" "2" "3"]] (repl-sync s c))
    (repl-sync s "(throw (ex-info \"e1\" {}))")
    (let [prompt (ev/prompt-ns s)
          items (:items @(ev/history s))
          r (quiet "(+ 40 2)")]
      (is (= :ok (:status r)))
      (is (= "42" (:printed r)))
      (is (= :error (:status (quiet "(throw (ex-info \"e2\" {}))"))))
      (is (= :ok (:status (quiet "(in-ns 'jonquil.quiet-moved)"))))
      (is (= items (:items @(ev/history s))) "no history entry")
      (is (= prompt (ev/prompt-ns s)) "the prompt namespace didn't move")
      (is (= "[3 2 1 \"e1\"]" (:printed (repl-sync s "[*1 *2 *3 (ex-message *e)]")))))))

(deftest quiet-eval-runs-in-the-buffer-namespace-test
  (let [s (session/make-session)]
    (repl-sync s "(ns jonquil.quiet-buf) (def here :buf)")
    (repl-sync s "(in-ns 'user)")
    (is (= ":buf" (:printed (run ev/eval! s "here" {:quiet "T" :ns-source "(ns jonquil.quiet-buf)\n(+ 1 2)"}))))
    (is (= :ok (:status (run ev/eval! s "(+ 1 2)" {:quiet "T" :ns-source "(ns no.such.quiet)"})))
        "a buffer namespace that doesn't exist yet falls back to the prompt's")
    (remove-ns 'jonquil.quiet-buf)))

(deftest quiet-eval-auto-require-reaches-the-console-test
  ;; a quiet eval that's the first in a project window still
  ;; tells the person about the auto-require, as Jonquil's own line
  (let [s (session/make-session)
        dir (str (temp-dirs/temp-dir! "jonquil-quiet-ar-"))
        out (atom [])]
    (swap! (:state s) assoc :project-dir dir :auto-require '[clojure.set] :auto-require-dir dir)
    (is (= :ok (:status (run ev/eval! s "1" {:quiet "T" :on-output (fn [k t] (swap! out conj [k t]))}))))
    (is (some (fn [[k t]] (and (= :system k) (re-find #"auto-require: clojure.set" t))) @out) (pr-str @out))
    (is (not-any? (fn [[k t]] (and (= :out k) (re-find #"auto-require" t))) @out))))

(defn- frames-sync [s]
  (let [p (promise)]
    (ev/error-frames! s (fn [d] (deliver p d)))
    (deref p 2000 :timeout)))

(deftest error-frames-test
  (let [s (session/make-session)]
    (testing "no error yet"
      (is (= {:note "No error yet."} (frames-sync s))))
    (testing "a REPL throw is the last error"
      (repl-sync s "(/ 1 0)")
      (is (= "ArithmeticException: Divide by zero" (:title (frames-sync s)))))
    (testing "a quiet throw leaves it"
      (run ev/eval! s "(throw (ex-info \"quiet\" {}))" {:quiet true})
      (is (= "ArithmeticException: Divide by zero" (:title (frames-sync s)))))))

(deftest debug-mode-test
  (let [s (session/make-session)
        toggle (fn [] (let [p (promise)] (ev/toggle-debug-mode! s (fn [r] (deliver p r))) (deref p 2000 :timeout)))]
    (if (debugger/available?)
      (try
        (is (= {:on? true} (toggle)))
        (is (= {:on? false} (toggle)) "a second toggle reads the runtime's mode and turns it off")
        (finally (debugger/set-debug-mode! false)))
      (do (is (= {:error "Frames need a Jolt with jolt.debug (newer than this one)."} (toggle)))
          ;; a Jolt with jolt.profile (some builds have none): line counting stays off
          (when-let [instrumenting? (try (requiring-resolve 'jolt.profile/instrumenting?) (catch Throwable _ nil))]
            (is (false? (instrumenting?)) "line counting stays off"))))))

(deftest start-local-test
  (let [s (session/make-session)]
    (repl-sync s "(/ 1 0)")
    (binding [debugger/*frames-fn* (fn [_] [{:fn 'f :file nil :line 1 :locals {'xs [1 2]}}])]
      (is (= 2 (:total (inspect-sync s :start-local {:frame 0 :local "xs" :rows 10 :cols 40}))))
      (is (= "xs" (:path (inspect-sync s :start-local {:frame 0 :local "xs" :label "xs" :rows 10 :cols 40})))
          "a local is labelled by its name")
      (is (= {:error "That local is gone."} (inspect-sync s :start-local {:frame 0 :local "zz" :rows 10 :cols 40}))))))

(defn- frame-eval-sync [s i code error-id]
  (let [p (promise)]
    (ev/eval-in-frame! s {:frame-i i :code code :error-id error-id} (fn [r] (deliver p r)))
    (deref p 3000 :timeout)))

(deftest eval-in-frame-test
  (let [s (session/make-session)]
    (is (= {:error "No error yet."} (frame-eval-sync s 0 "1" nil)))
    (repl-sync s "(/ 1 0)")
    (binding [debugger/*frames-fn* (fn [_] [{:fn 'demo.core/inner :file nil :line 1 :locals {'x 21 'y 42}}])]
      (let [id (:error-id (frames-sync s))]
        (is (= {:out "" :text "63"} (frame-eval-sync s 0 "(+ x y)" id)))
        (is (= {:error "The panel shows an older error: show the frames again."} (frame-eval-sync s 0 "(+ x y)" (str id "x"))) "a stale panel is refused")
        (is (= {:error "The panel shows an older error: show the frames again."} (inspect-sync s :start-local {:frame 0 :local "x" :rows 10 :cols 40 :error-id (str id "x")})))
        (is (= {:error "ArithmeticException: Divide by zero"} (frame-eval-sync s 0 "(/ x 0)" id)))
        (is (= "ArithmeticException: Divide by zero" (:title (frames-sync s))) "the form's own throw isn't the last error")))))

(deftest eval-in-frame-stop-test
  (let [s (session/make-session)]
    (repl-sync s "(/ 1 0)")
    (binding [debugger/*frames-fn* (fn [_] [{:fn 'user/f :file nil :line 1 :locals {}}])]
      (let [p (promise)]
        (ev/eval-in-frame! s {:frame-i 0 :code "(loop [] (recur))" :error-id nil} (fn [r] (deliver p r)))
        (Thread/sleep 300)
        (ev/interrupt! s)
        (is (= {:error "Stopped."} (deref p 5000 :timeout)) "Stop reaches a frame evaluation")))))

;; --- Break on error ----------------------------------------------------------

(defn- fake-break [handler thunk]
  (try (thunk) (catch Throwable t (handler t []) (throw t))))

(defn- toggle-break-sync [s]
  (let [p (promise)]
    (ev/toggle-break! s (fn [r] (deliver p r)))
    (deref p 2000 :timeout)))

(deftest break-on-error-test
  (with-redefs [debugger/*break-fn* fake-break]
    (let [s (session/make-session)
          paused (atom (promise))
          resumed (atom 0)]
      (ev/set-break-handlers! s {:on-pause (fn [d] (deliver @paused d))
                                 :on-resume (fn [_] (swap! resumed inc))})
      (testing "off by default"
        (is (= :error (:status (repl-sync s "(/ 1 0)"))))
        (is (not (realized? @paused))))
      (is (= {:on? true} (toggle-break-sync s)))
      (testing "an error pauses until Continue, then completes as the error"
        (let [done (promise)]
          (session/submit-repl! s "(/ 1 0)" {:on-complete (fn [r] (deliver done r))})
          (is (= "ArithmeticException: Divide by zero" (:title (deref @paused 3000 nil))))
          (is (not (realized? done)))
          (is (true? (ev/continue-break! s)))
          (is (= :error (:status (deref done 3000 :timeout))))
          (is (= 1 @resumed))))
      (testing "a quiet evaluation never pauses"
        (reset! paused (promise))
        (is (= :error (:status (run session/submit-repl! s "(/ 1 0)" {:quiet true}))))
        (is (not (realized? @paused))))
      (testing "nothing paused"
        (is (false? (ev/continue-break! s))))
      (is (= {:on? false} (toggle-break-sync s)))
      (testing "off again"
        (is (= :error (:status (repl-sync s "(/ 1 0)"))))
        (is (not (realized? @paused)))))))

;; --- trace (LM4) -------------------------------------------------------------

(defn- trace-sync [s op args]
  (let [p (promise)]
    (ev/trace-op! s op args (fn [r] (deliver p r)))
    (deref p 2000 :timeout)))

(deftest trace-in-process-test
  (let [s (session/make-session)]
    (try
      (repl-sync s "(defn ttf [x] (* 10 x))")
      (is (= {:traced "user/ttf"} (trace-sync s :trace {:sym "ttf" :ns "user"})))
      (is (= "20" (:printed (repl-sync s "(ttf 2)"))))
      (let [{:keys [entries]} (trace-sync s :log {:since -1})
            id (:id (first entries))]
        (is (= ["(user/ttf 2)"] (mapv :args entries)))
        (is (= ["20"] (mapv :ret entries)))
        (is (re-find #"\b20\b" (pr-str (inspect-sync s :start-trace {:id id :part :ret :rows 10 :cols 40})))))
      (is (= {:count 1} (trace-sync s :untrace-all {})))
      (finally (trace-sync s :untrace-all {}) (trace-sync s :clear {})))))

;; --- live results (LM1) ------------------------------------------------------

(deftest results-keep-a-ref-test
  (let [s (session/make-session)
        ok (repl-sync s "(+ 1 2)")
        err (repl-sync s "(/ 1 0)")
        quiet (run session/submit-repl! s "(+ 4 5)" {:quiet true})]
    (is (= :value (:kind (:ref ok))))
    (is (= :exception (:kind (:ref err))))
    (is (nil? (:ref quiet)) "a quiet evaluation keeps nothing")
    (repl-sync s "(+ 10 10)")
    (is (re-find #"\b3\b" (pr-str (inspect-sync s :start-result {:id (:id (:ref ok)) :epoch (:epoch (:ref ok)) :rows 10 :cols 40})))
        "the first result, by its ref, after later ones")
    (is (= "3" (:path (inspect-sync s :start-result {:id (:id (:ref ok)) :epoch (:epoch (:ref ok)) :label "3" :rows 10 :cols 40})))
        "a clicked result is labelled by its line, not *1")))

;; --- the break handlers hear each evaluation start and end -----------------------

(defn- handler-events
  "Break handlers that log [:start id] and [:end id completed?] to events,
  completed? being whether the evaluation's own on-complete ran first."
  [events completed]
  {:on-eval-start (fn [id] (swap! events conj [:start id]))
   :on-eval-end (fn [id] (swap! events conj [:end id @completed]))})

(deftest eval-start-and-end-handlers-test
  (let [s (session/make-session)
        events (atom [])
        completed (atom false)
        repl! (fn [code opts]
                (reset! completed false)
                (let [done (promise)]
                  (session/submit-repl! s code (assoc opts :on-complete (fn [r] (reset! completed true) (deliver done r))))
                  (let [r (deref done 5000 :timeout)]
                    ;; the end handler runs just after on-complete
                    (loop [n 0] (when (and (< n 100) (not= :end (first (peek @events)))) (Thread/sleep 20) (recur (inc n))))
                    r)))]
    (ev/set-break-handlers! s (handler-events events completed))
    (repl! "(+ 1 2)" {})
    (let [[[k1 id1] [k2 id2 done?]] @events]
      (is (= [:start :end] [k1 k2]))
      (is (and (some? id1) (identical? id1 id2)) "the same evaluation's id")
      (is (true? done?) "the end comes after the evaluation's own on-complete"))
    (let [first-id (second (first @events))]
      (reset! events [])
      (session/submit-repl! s "(+ 4 5)" {:quiet true :on-complete (fn [_])})
      (Thread/sleep 300)
      (is (= [] @events) "a quiet evaluation calls neither")
      (repl! "(+ 1 2)" {})
      (is (not (identical? first-id (second (first @events)))) "each evaluation has its own id"))
    (ev/set-break-handlers! s {:on-eval-start (fn [_] (throw (ex-info "boom" {})))
                               :on-eval-end (fn [_] (throw (ex-info "boom" {})))})
    (is (= "3" (:printed (repl! "(+ 1 2)" {}))) "throwing handlers don't stop the evaluation")))

(deftest fibers-op-test
  (let [s (session/make-session)
        op (fn [k args] (let [p (promise)] (ev/fibers-op! s k args (fn [r] (deliver p r))) (deref p 5000 :timeout)))]
    (if-not (jonquil.fibers-rt/available?)
      (is (= {:error "Processes need a Jolt with jolt.fibers."} (op :list {})))
      (do (is (= {:watching? true} (op :watch {})))
          (run-sync s "(def fib-stop (atom false)) (jolt.fibers/spawn (fn [] (loop [] (when-not @fib-stop (jolt.fibers/yield) (recur)))))")
          (let [{:keys [fibers]} (op :list {})
                id (:id (first fibers))]
            (is (#{:running :ready :parked} (:state (first fibers))))
            (is (= {:ok true} (op :interrupt {:id id}))))))))

(deftest line-counts-test
  (let [s (session/make-session)
        call (fn [f & args] (let [p (promise)] (apply f s (concat args [(fn [r] (deliver p r))])) (deref p 5000 :timeout)))
        mode (try ((requiring-resolve 'jolt.profile/instrument-mode)) (catch Throwable _ nil))
        f (io/file (temp-dirs/temp-dir! "jonquil-session-lc-") "lc.clj")]
    (if-not (requiring-resolve 'jonquil.line-counts/available?)
      (is false "jonquil.line-counts loads")
      (try
        (spit f "(ns jonquil.session-lc)\n(defn twice [] (dotimes [_ 2] (inc 1)))\n(twice)\n")
        (let [on (call ev/toggle-line-counts!)]
          (if (:error on)
            (is (= {:error "Line counts need a Jolt with jolt.profile."} on))
            (do (is (= {:on? true} on))
                (run-sync s (str "(load-file " (pr-str (.getPath f)) ")"))
                (is (= 1 (get-in (call ev/line-counts! (.getPath f)) [:counts 3])) "the call on line 3 ran once")
                (is (= {:ok true} (call ev/clear-line-counts!)))
                (is (= {} (:counts (call ev/line-counts! (.getPath f)))))
                (testing "a Run with :clear-line-counts? counts that Run alone"
                  (dotimes [_ 2]
                    (run ev/eval! s (slurp f) {:run? true :path (.getPath f) :clear-line-counts? true}))
                  (is (= 1 (get-in (call ev/line-counts! (.getPath f)) [:counts 3])) "not 2"))
                (is (= :counts (:mode (call ev/line-counts! (.getPath f)))) "a fetch says the runtime's mode")
                (is (= {:on? false} (call ev/toggle-line-counts!))))))
        (finally (when mode ((requiring-resolve 'jolt.profile/instrument!) mode))
                 (when-not mode (try ((requiring-resolve 'jolt.profile/instrument!) false) (catch Throwable _ nil))))))))

;; --- inspect! edges: gone, lazy and failing values ----------------------------

(deftest inspect-gone-and-error-test
  (let [s (session/make-session)]
    (testing "a result whose ref is not kept any more"
      (is (= {:error "That result is gone."}
             (inspect-sync s :start-result {:id -1 :epoch "none" :rows 10 :cols 40}))))
    (testing "a trace call that is not in the log"
      (is (= {:error "That call is gone."}
             (inspect-sync s :start-trace {:id -1 :part :ret :rows 10 :cols 40}))))
    (testing "an op the view cannot run reports the failure through on-view"
      (is (= {:path "" :info "nil" :meta-action nil :header "" :leaf "nil"
              :note "No matching clause: :no-such-op"}
             (inspect-sync s :no-such-op {:rows 10 :cols 40}))))))

(deftest inspect-lazy-trace-value-test
  (let [s (session/make-session)]
    (try
      (repl-sync s "(defn fz-lz [] (map inc [1 2]))")
      (trace-sync s :trace {:sym "fz-lz" :ns "user"})
      (is (= "(2 3)" (:printed (repl-sync s "(fz-lz)"))))
      (let [id (:id (first (:entries (trace-sync s :log {:since -1}))))]
        (is (= {:error "That value was a lazy seq nothing had realized, so it wasn't kept."}
               (inspect-sync s :start-trace {:id id :part :ret :rows 10 :cols 40}))))
      (finally (trace-sync s :untrace-all {}) (trace-sync s :clear {})))))

(deftest inspect-def-into-a-missing-ns-test
  (let [s (session/make-session)]
    (swap! (:state s) assoc :prompt-ns 'fz.no-such-ns)
    (is (= {:error "No namespace: fz.no-such-ns found"}
           (inspect-sync s :def {:name "v"})))))

(deftest inspect-throwing-on-view-test
  (let [s (session/make-session) calls (atom 0) p (promise)]
    (ev/inspect! s :start {:rows 10 :cols 40}
                 (fn [r] (swap! calls inc) (deliver p r) (throw (ex-info "ov" {}))))
    (deref p 2000 nil)
    (Thread/sleep 200)
    (is (= 1 @calls) "called once; the throw is swallowed and nothing else is sent")))

;; --- breakpoints (LM5) ------------------------------------------------------------

(defn- set-breakpoints-sync [s on?]
  (let [p (promise)] (ev/set-breakpoints! s on? (fn [r] (deliver p r))) (deref p 3000 :timeout)))

(def ^:private bp-fn-text
  "(defn bp-sess [x]\n  (let [y (* x 2)]\n    (+ y 1)))")

(defn- define-bp-fn! [s]
  (let [{t :text} (bp/instrument bp-fn-text [3]
                                 (debugger/macro-heads "user" (bp/head-symbols bp-fn-text)))]
    (repl-sync s t)))

(deftest breakpoints-pause-only-the-worker-of-a-persons-eval-test
  (if-not (debugger/break-available?)
    (is true "skipped: this Jolt has no jolt.debug")
    (let [s (session/make-session)
          paused (atom (promise))]
      (try
        (ev/set-break-handlers! s {:on-pause (fn [d] (deliver @paused d)) :on-resume (fn [_])})
        (is (:on? (set-breakpoints-sync s true)))
        (is (= :ok (:status (define-bp-fn! s))))
        (testing "a person's evaluation pauses at the breakpoint"
          (let [done (promise)]
            (session/submit-repl! s "(bp-sess 20)" {:on-complete (fn [r] (deliver done r))})
            (is (= "Breakpoint at line 3" (:title (deref @paused 5000 nil))))
            (is (true? (ev/continue-break! s)))
            (is (= "41" (:printed (deref done 5000 :timeout))))))
        (testing "a quiet evaluation runs through"
          (reset! paused (promise))
          (is (= "41" (:printed (run session/submit-repl! s "(bp-sess 20)" {:quiet "T"}))))
          (is (not (realized? @paused))))
        (testing "another thread runs through, even during a person's evaluation"
          (reset! paused (promise))
          (is (= "41" (:printed (repl-sync s "@(future (bp-sess 20))"))))
          (is (not (realized? @paused))))
        (testing "a thread outside any evaluation runs through"
          (is (= 41 (deref (future ((resolve 'user/bp-sess) 20)) 5000 :blocked)))
          (is (not (realized? @paused))))
        (finally (set-breakpoints-sync s false) (debugger/set-debug-mode! false))))))

(deftest breakpoints-on-and-macro-heads-test
  (let [s (session/make-session)
        p (promise)]
    (ev/macro-heads! s "user" ["when" "nope"] (fn [r] (deliver p r)))
    (is (= {:heads {"when" {:var "clojure.core/when" :macro true} "nope" nil} :ns-found? true}
           (deref p 3000 :timeout)))
    (let [p2 (promise)]
      (ev/macro-heads! s "no.such.buffer-ns" ["when" "go-loop"] (fn [r] (deliver p2 r)))
      (is (false? (:ns-found? (deref p2 3000 :timeout))) "a namespace not loaded yet is said so"))
    (is (false? (ev/breakpoints-on? s)) "off until armed")
    (if-not (debugger/break-available?)
      (is (:error (set-breakpoints-sync s true)))
      (try
        (is (:on? (set-breakpoints-sync s true)))
        (is (true? (ev/breakpoints-on? s)))
        (set-breakpoints-sync s false)
        (is (false? (ev/breakpoints-on? s)))
        (finally (debugger/set-debug-mode! false))))))

;; --- stepping (LM5) ------------------------------------------------------------------

(def ^:private step-text
  ;; a dot on line 2 of sa, and one on line 7 in its caller sb
  "(defn sa [x]\n  (let [y (inc x)]\n    (str y)\n    (* y 2)))\n(defn sb [x]\n  (let [r (sa x)]\n    (+ r 1)))")

(defn- define-step-fns! [s]
  (repl-sync s (:text (bp/instrument step-text [2 7]
                                     (debugger/macro-heads "user" (bp/head-symbols step-text))))))

(defn- step-sync
  ([ev] (step-sync ev :step))
  ([ev mode]
   (let [p (promise)] (ev/step-break! ev mode (fn [r] (deliver p r))) (deref p 20000 :timeout))))

(deftest stepping-in-process-test
  (if-not (debugger/break-available?)
    (is true "skipped: this Jolt has no jolt.debug")
    (let [s (session/make-session)
          paused (atom (promise))
          next-pause (fn [] (let [d (deref @paused 5000 nil)] (reset! paused (promise)) d))]
      (try
        (ev/set-break-handlers! s {:on-pause (fn [d] (deliver @paused d)) :on-resume (fn [_])})
        (is (:on? (set-breakpoints-sync s true)))
        (is (= :ok (:status (define-step-fns! s))))
        (testing "Step from a breakpoint pauses at the next line, then the caller's"
          (let [done (promise)]
            (session/submit-repl! s "(sb 1)" {:on-complete (fn [r] (deliver done r))})
            (is (= "Breakpoint at line 2" (:title (next-pause))))
            (is (true? (step-sync s)))
            (is (= "Stepped to line 3" (:title (next-pause))))
            (is (true? (step-sync s)))
            (is (= "Stepped to line 4" (:title (next-pause))))
            (is (true? (step-sync s)))
            (is (= "Breakpoint at line 7" (:title (next-pause))) "back in the caller")
            (is (true? (ev/continue-break! s)))
            (is (= "5" (:printed (deref done 5000 :timeout))))))
        (testing "Continue turns stepping off: only the breakpoints pause"
          (let [done (promise)]
            (session/submit-repl! s "(sb 1)" {:on-complete (fn [r] (deliver done r))})
            (is (= "Breakpoint at line 2" (:title (next-pause))))
            (is (true? (ev/continue-break! s)))
            (is (= "Breakpoint at line 7" (:title (next-pause))))
            (is (true? (ev/continue-break! s)))
            (is (= "5" (:printed (deref done 5000 :timeout))))))
        (testing "Stop while stepping ends the run, and the next one starts with stepping off"
          (let [done (promise)]
            (session/submit-repl! s "(sb 1)" {:on-complete (fn [r] (deliver done r))})
            (is (some? (next-pause)))
            (is (true? (step-sync s)))
            (is (= "Stepped to line 3" (:title (next-pause))))
            (ev/interrupt! s)
            (is (= :interrupted (:status (deref done 5000 :timeout))))
            (let [done2 (promise)]
              (session/submit-repl! s "(sb 1)" {:on-complete (fn [r] (deliver done2 r))})
              (is (= "Breakpoint at line 2" (:title (next-pause))) "not a step point")
              (ev/continue-break! s)
              (is (= "Breakpoint at line 7" (:title (next-pause))))
              (ev/continue-break! s)
              (is (= "5" (:printed (deref done2 5000 :timeout)))))))
        (testing "a Step whose run ends without pausing leaves stepping off for the next run"
          (let [done (promise)]
            (session/submit-repl! s "(sa 1)" {:on-complete (fn [r] (deliver done r))})
            (is (= "Breakpoint at line 2" (:title (next-pause))))
            (step-sync s) (next-pause) (step-sync s) (next-pause)
            (is (true? (step-sync s)) "the last line: the run ends while stepping")
            (is (= "4" (:printed (deref done 5000 :timeout))))
            (let [done2 (promise)]
              (session/submit-repl! s "(sa 1)" {:on-complete (fn [r] (deliver done2 r))})
              (is (= "Breakpoint at line 2" (:title (next-pause))))
              (ev/continue-break! s)
              (is (= "4" (:printed (deref done2 5000 :timeout)))))))
        (finally (set-breakpoints-sync s false) (debugger/set-debug-mode! false))))))

(deftest step-at-a-break-on-error-pause-does-nothing-test
  (if-not (debugger/break-available?)
    (is true "skipped: this Jolt has no jolt.debug")
    (let [s (session/make-session)
          paused (promise)
          done (promise)]
      (try
        (ev/set-break-handlers! s {:on-pause (fn [d] (deliver paused d)) :on-resume (fn [_])})
        (is (= {:on? true} (toggle-break-sync s)))
        (session/submit-repl! s "(/ 1 0)" {:on-complete (fn [r] (deliver done r))})
        (is (= "ArithmeticException: Divide by zero" (:title (deref paused 5000 nil))))
        (is (false? (step-sync s)) "Step works at a breakpoint, not at an error")
        (is (not (realized? done)) "the error is still paused")
        (is (nil? @(:stepping @(:state s))))
        (is (true? (ev/continue-break! s)))
        (is (= :error (:status (deref done 5000 :timeout))))
        (finally (toggle-break-sync s))))))

(deftest another-sessions-end-leaves-a-step-alone-test
  (if-not (debugger/break-available?)
    (is true "skipped: this Jolt has no jolt.debug")
    (let [a (session/make-session)
          b (session/make-session)
          text "(defn s2 [x]\n  (Thread/sleep 300)\n  (let [y (inc x)]\n    (* y 2)))"
          paused (atom (promise))
          next-pause (fn [] (let [d (deref @paused 5000 nil)] (reset! paused (promise)) d))]
      (try
        (ev/set-break-handlers! a {:on-pause (fn [d] (deliver @paused d)) :on-resume (fn [_])})
        (is (:on? (set-breakpoints-sync a true)))
        (repl-sync a (:text (bp/instrument text [2] (debugger/macro-heads "user" (bp/head-symbols text)))))
        (let [done (promise)]
          (session/submit-repl! a "(s2 1)" {:on-complete (fn [r] (deliver done r))})
          (is (= "Breakpoint at line 2" (:title (next-pause))))
          (is (true? (step-sync a)))
          ;; while A sleeps on line 2, B runs an evaluation to its end
          (is (= "3" (:printed (repl-sync b "(+ 1 2)"))))
          (is (= "Stepped to line 3" (:title (next-pause))) "B's end didn't end A's step")
          (ev/continue-break! a)
          (is (= "4" (:printed (deref done 5000 :timeout)))))
        (is (empty? @debugger/stepping-any))
        (finally (set-breakpoints-sync a false) (debugger/set-debug-mode! false))))))

(deftest a-step-off-the-end-leaves-no-entry-test
  (if-not (debugger/break-available?)
    (is true "skipped: this Jolt has no jolt.debug")
    (let [s (session/make-session)
          text "(defn s3 [x]\n  (inc x))"
          paused (promise)
          done (promise)]
      (try
        (ev/set-break-handlers! s {:on-pause (fn [d] (deliver paused d)) :on-resume (fn [_])})
        (is (:on? (set-breakpoints-sync s true)))
        (repl-sync s (:text (bp/instrument text [2] (debugger/macro-heads "user" (bp/head-symbols text)))))
        (session/submit-repl! s "(s3 1)" {:on-complete (fn [r] (deliver done r))})
        (is (some? (deref paused 5000 nil)))
        (is (true? (step-sync s)) "the last line: the run ends while stepping")
        (is (= "2" (:printed (deref done 5000 :timeout))))
        (is (empty? @debugger/stepping-any) "nothing left to make step points throw")
        (finally (set-breakpoints-sync s false) (debugger/set-debug-mode! false))))))

(deftest stopping-a-session-ends-its-step-test
  (let [s (session/make-session)
        t (Thread. (fn []))]
    (reset! (:stepping @(:state s)) {:thread t :mode :step :depth 1})
    (swap! debugger/stepping-any conj t)
    (ev/stop! s)
    (is (not (contains? @debugger/stepping-any t)) "a closed window leaves no entry")))

;; --- Step Over and Step Out (LM5) -------------------------------------------------------

(def ^:private over-out-text
  ;; a holds a dot it never reaches, so its lines are step points; b's dot
  ;; is on the line that calls a
  "(defn a [x]\n  (when (neg? x)\n    (str \"never\"))\n  (let [y (inc x)]\n    (* y 2)))\n(defn b [x]\n  (let [r (a x)]\n    (+ r 1)))")

(deftest step-over-and-out-in-process-test
  (if-not (debugger/break-available?)
    (is true "skipped: this Jolt has no jolt.debug")
    (let [s (session/make-session)
          paused (atom (promise))
          next-pause (fn [] (let [d (deref @paused 5000 nil)] (reset! paused (promise)) d))
          start (fn [] (let [done (promise)]
                         (session/submit-repl! s "(b 1)" {:on-complete (fn [r] (deliver done r))})
                         (is (= "Breakpoint at line 7" (:title (next-pause))))
                         done))
          finish (fn [done] (ev/continue-break! s) (is (= "5" (:printed (deref done 5000 :timeout)))))]
      (try
        (ev/set-break-handlers! s {:on-pause (fn [d] (deliver @paused d)) :on-resume (fn [_])})
        (is (:on? (set-breakpoints-sync s true)))
        (repl-sync s (:text (bp/instrument over-out-text [3 7]
                                           (debugger/macro-heads "user" (bp/head-symbols over-out-text)))))
        (testing "Step Over from the call line stays in b"
          (let [done (start)]
            (is (true? (step-sync s :over)))
            (is (= "Stepped to line 8" (:title (next-pause))))
            (finish done)))
        (testing "Step Into goes into a"
          (let [done (start)]
            (is (true? (step-sync s :step)))
            (is (= "Stepped to line 2" (:title (next-pause))))
            (finish done)))
        (testing "Step Out from inside a lands back in b"
          (let [done (start)]
            (step-sync s :step)
            (is (= "Stepped to line 2" (:title (next-pause))))
            (is (true? (step-sync s :out)))
            (is (= "Stepped to line 8" (:title (next-pause))))
            (finish done)))
        (testing "Step Out from the outermost frame runs to the end, as Continue"
          (let [done (start)]
            (is (true? (step-sync s :out)))
            (is (= "5" (:printed (deref done 5000 :timeout))))))
        (finally (set-breakpoints-sync s false) (debugger/set-debug-mode! false))))))

(deftest step-all-steps-into-a-form-with-no-dot-in-process-test
  (if-not (debugger/break-available?)
    (is true "skipped: this Jolt has no jolt.debug")
    (let [s (session/make-session)
          paused (atom (promise))
          next-pause (fn [] (let [d (deref @paused 5000 nil)] (reset! paused (promise)) d))
          heads (debugger/macro-heads "user" (bp/head-symbols over-out-text))
          step-from-7 (fn []
                        (let [done (promise)]
                          (session/submit-repl! s "(b 1)" {:on-complete (fn [r] (deliver done r))})
                          (is (= "Breakpoint at line 7" (:title (next-pause))))
                          (is (true? (step-sync s :step)))
                          (let [t (:title (next-pause))]
                            (ev/continue-break! s)
                            (is (= "5" (:printed (deref done 5000 :timeout))))
                            t)))]
      (try
        (ev/set-break-handlers! s {:on-pause (fn [d] (deliver @paused d)) :on-resume (fn [_])})
        (is (:on? (set-breakpoints-sync s true)))
        (testing "a dot in b only: a runs through"
          (repl-sync s (:text (bp/instrument over-out-text [7] heads)))
          (is (= "Stepped to line 8" (step-from-7))))
        (testing "an instrumented tab: Step Into goes into a, which holds no dot"
          (repl-sync s (:text (bp/instrument over-out-text [7] (assoc heads :step-all? true))))
          (is (= "Stepped to line 2" (step-from-7))))
        (finally (set-breakpoints-sync s false) (debugger/set-debug-mode! false))))))

(defn- over-run
  "Instruments text with dots, calls call, and answers the titles of the
  pauses as steps (a seq of :step/:over/:out) are taken one by one after
  the first pause, then the printed value once it Continues."
  [text dots call steps]
  (let [s (session/make-session)
        paused (atom (promise))
        next-pause (fn [] (let [d (deref @paused 5000 nil)] (reset! paused (promise)) (:title d)))]
    (try
      (ev/set-break-handlers! s {:on-pause (fn [d] (deliver @paused d)) :on-resume (fn [_])})
      (set-breakpoints-sync s true)
      (repl-sync s (:text (bp/instrument text dots (debugger/macro-heads "user" (bp/head-symbols text)))))
      (let [done (promise)
            _ (session/submit-repl! s call {:on-complete (fn [r] (deliver done r))})
            titles (into [(next-pause)]
                         (map (fn [mode] (step-sync s mode) (next-pause)))
                         steps)]
        (ev/continue-break! s)
        (conj titles (:printed (deref done 5000 :timeout))))
      (finally (set-breakpoints-sync s false) (debugger/set-debug-mode! false)))))

(deftest over-skips-a-recursive-call-and-returns-to-the-caller-test
  (if-not (debugger/break-available?)
    (is true "skipped: this Jolt has no jolt.debug")
    (is (= ["Breakpoint at line 8" "Stepped to line 2" "Stepped to line 4" "Stepped to line 5" "Stepped to line 9" "2"]
           (over-run (str "(defn r [n]\n  (when (neg? n)\n    (str \"never\"))\n  (if (pos? n)\n"
                          "    (+ 1 (r (dec n)))\n    0))\n(defn rc []\n  (let [v (r 2)]\n    v))")
                     [3 8] "(rc)" [:step :over :over :over])))))

(deftest over-at-the-end-of-a-function-a-library-loop-calls-test
  ;; documented: the loop (mapv) has no frame to return to, so Step Over from
  ;; f's last line pauses in f's next call, as Chrome's debugger does
  (if-not (debugger/break-available?)
    (is true "skipped: this Jolt has no jolt.debug")
    (is (= ["Breakpoint at line 6" "Stepped to line 2" "Stepped to line 4" "Stepped to line 2" "3"]
           (over-run (str "(defn f [x]\n  (when (neg? x)\n    (str \"never\"))\n  (inc x))\n"
                          "(defn c []\n  (let [v (mapv f [1 2 3])]\n    (count v)))")
                     [3 6] "(c)" [:step :over :over])))))

(deftest out-lands-on-the-line-after-a-shadowing-let-test
  (if-not (debugger/break-available?)
    (is true "skipped: this Jolt has no jolt.debug")
    (is (= ["Breakpoint at line 6" "Stepped to line 2" "Stepped to line 7" "{:a 1, :b 2}"]
           (over-run (str "(defn f [m]\n  (when (nil? m)\n    (str \"never\"))\n  (assoc m :a 1))\n"
                          "(defn g [m]\n  (let [m (f m)]\n    (assoc m :b 2)))")
                     [3 6] "(g {})" [:step :out]))
        "a let rebinding the param m must not hide g's next line from Step Out")))

(deftest over-runs-a-lazy-call-through-test
  (if-not (debugger/break-available?)
    (is true "skipped: this Jolt has no jolt.debug")
    (is (= ["Breakpoint at line 6" "Stepped to line 7" "11"]
           (over-run (str "(defn g [x]\n  (when (neg? x)\n    (str \"never\"))\n  (* x 10))\n"
                          "(defn h [xs]\n  (let [v (first (map g xs))]\n    (inc v)))")
                     [3 6] "(h [1 2])" [:over])))))

(deftest over-stops-at-a-dot-in-the-callee-test
  (if-not (debugger/break-available?)
    (is true "skipped: this Jolt has no jolt.debug")
    (is (= ["Breakpoint at line 4" "Breakpoint at line 2" "2"]
           (over-run "(defn k [x]\n  (inc x))\n(defn kc []\n  (let [v (k 1)]\n    v))"
                     [2 4] "(kc)" [:over])))))

;; UF6: Selection and Form evals (:ns-source, not :run?) go in the file's
;; namespace, as jonquil.nrepl.jvm does, and the prompt stays put

(deftest buffer-ns-eval-leaves-prompt-test
  (let [s (session/make-session)]
    (run session/run-definitions! s "(ns demo.uf6s)")
    (repl-sync s "(in-ns 'user)")
    (is (= "\"demo.uf6s\"" (:printed (run ev/eval! s "(str *ns*)" {:ns-source "(ns demo.uf6s)"}))))
    (is (= 'user (ev/prompt-ns s)))
    (remove-ns 'demo.uf6s)))

(deftest buffer-ns-not-loaded-is-a-notice-test
  (let [s (session/make-session)
        r (run ev/eval! s "(def x 1)" {:ns-source "(ns never.loaded.uf6)"})]
    (is (= :notice (:status r)))
    (is (= (clj/not-loaded-message "never.loaded.uf6") (:text r)))
    (is (nil? (find-ns 'never.loaded.uf6)))))

(deftest console-line-still-moves-prompt-test
  (let [s (session/make-session)]
    (run session/run-definitions! s "(ns demo.uf6c)")
    (repl-sync s "(in-ns 'user)")
    (repl-sync s "(in-ns 'demo.uf6c)")
    (is (= 'demo.uf6c (ev/prompt-ns s)))
    (remove-ns 'demo.uf6c)))

(deftest no-ns-form-uses-prompt-test
  (let [s (session/make-session)]
    (run session/run-definitions! s "(ns demo.uf6n)")
    (repl-sync s "(in-ns 'demo.uf6n)")
    (is (= "\"demo.uf6n\"" (:printed (run ev/eval! s "(str *ns*)" {:ns-source "(+ 1 2)"}))))
    (remove-ns 'demo.uf6n)))

(deftest buffer-ns-auto-required-first-test
  ;; review #2: a first Run Form in a file the project auto-requires runs
  ;; there, since auto-require loads the namespace before the check
  (let [s (session/make-session)
        dir (str (temp-dirs/temp-dir! "jonquil-uf6-ar-"))]
    (spit (io/file dir "deps.edn") "{:paths [\"src\"]}")
    (io/make-parents (io/file dir "src/demo/uf6ar.clj"))
    (spit (io/file dir "src/demo/uf6ar.clj") "(ns demo.uf6ar)\n(def loaded :yes)\n")
    (swap! (:state s) assoc :project-dir dir :auto-require '[demo.uf6ar] :auto-require-dir dir)
    (is (= ":yes" (:printed (run ev/eval! s "loaded" {:ns-source "(ns demo.uf6ar)"}))))
    (is (= 'user (ev/prompt-ns s)))))

(deftest buffer-ns-notice-leaves-repl-vars-test
  (let [s (session/make-session)]
    (repl-sync s ":before")
    (is (= :notice (:status (run ev/eval! s "(/ 1 0)" {:ns-source "(ns never.loaded.uf6b)"}))))
    (is (= "[:before nil]" (:printed (repl-sync s "[*1 *e]"))))))
