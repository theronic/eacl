(ns eacl.consistency-test
  (:require [#?(:clj clojure.test :cljs cljs.test)
             :refer [deftest is]]
            [eacl.causal-token :as causal-token]
            [eacl.consistency :as consistency]
            [eacl.spicedb.consistency :as public-consistency]))

(def format-options
  {:current-kid :test
   :keyring {:test (vec (range 32))}
   :token-ttl-seconds 60})

(defn- error-data
  [f]
  (try
    (f)
    nil
    (catch #?(:clj clojure.lang.ExceptionInfo :cljs cljs.core.ExceptionInfo)
           error
      (ex-data error))))

(deftest public-consistency-descriptors-reject-unknown-fields-test
  (doseq [descriptor
          [(assoc
            (public-consistency/at-least-as-fresh "token")
            :unexpected true)
           (assoc
            (public-consistency/at-exact-snapshot "token")
            :unexpected true)]]
    (let [failure
          (error-data #(public-consistency/descriptor descriptor))]
      (is (= :eacl/unsupported-consistency (:type failure)))
      (is (= (:type failure) (:eacl/error failure)))
      (is (= descriptor (:consistency failure))))))

(deftest public-consistency-has-four-canonical-modes-test
  (is (= {:mode :minimize-latency}
         (public-consistency/descriptor nil)))
  (is (= {:mode :minimize-latency}
         (public-consistency/descriptor
          public-consistency/minimize-latency)))
  (is (= {:mode :fully-consistent}
         (public-consistency/descriptor
          public-consistency/fully-consistent)))
  (doseq [removed-mode [:local-snapshot :synchronized-head]]
    (let [failure
          (error-data #(public-consistency/descriptor removed-mode))]
      (is (= :eacl/unsupported-consistency (:type failure)))
      (is (= (:type failure) (:eacl/error failure)))
      (is (= removed-mode (:consistency failure))))))

(deftest the-longest-issuable-token-verifies-and-a-longer-one-is-never-issued-test
  ;; Scope at its maximum length, with an exact-locator string grown until
  ;; the token reaches the size bound: the longest token `issue` mints still
  ;; verifies, and one more locator character is refused when issued rather
  ;; than producing a token that verification rejects.
  (let [scope (apply str (repeat 4094 "\u20ac"))
        basis {:backend :test
               :source-id scope
               :branch scope
               :source-lifecycle #uuid "56e42789-dff4-5066-96c9-d275736f47e2"
               :basis-kind :ordinary
               :revision 41
               :exact-locator 41
               :backend-snapshot-id {:database-id :test :basis-t 41}}
        issue (fn [locator-length]
                (consistency/selected-basis-token
                 (assoc basis :exact-locator (apply str (repeat locator-length "\u0001")))
                 {:format-options format-options}))
        issued? #(nil? (error-data (fn [] (issue %))))
        longest (loop [low 1000 high 4096]
                  (if (= (inc low) high)
                    low
                    (let [middle (quot (+ low high) 2)]
                      (if (issued? middle) (recur middle high) (recur low middle)))))
        token (issue longest)
        bound causal-token/maximum-token-characters]
    (is (< (- bound 16) (count token) (inc bound)))
    (is (= scope (:source-id (causal-token/token-data format-options token))))
    (is (= {:type :eacl/invalid-zed-token :reason :too-large}
           (select-keys (error-data #(issue (inc longest))) [:type :reason])))))

(deftest selected-basis-token-uses-only-closed-basis-identity-test
  (let [basis
        {:backend :test
         :source-id "source"
         :branch nil
         :source-lifecycle #uuid "56e42789-dff4-5066-96c9-d275736f47e2"
         :basis-kind :ordinary
         :revision 41
         :exact-locator 41
         :backend-snapshot-id {:database-id :test :basis-t 41}}
        issued
        (consistency/selected-basis-token
         basis {:format-options format-options})
        payload (causal-token/token-data format-options issued)]
    (is (= 41 (:revision payload)))
    (is (= 41 (:exact-locator payload)))
    (is (= "source" (:source-id payload)))
    (is (= #uuid "56e42789-dff4-5066-96c9-d275736f47e2" (:source-lifecycle payload)))))
