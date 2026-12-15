(ns eacl.datahike.consistency-v3-test
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.walk]
            [datahike.api :as d]
            [eacl.backend.source :as source]
            [eacl.backend.v8 :as backend]
            [eacl.cache :as cache]
            [eacl.contract-support :as contract]
            [eacl.core :as eacl]
            [eacl.datahike.backend :as datahike-backend]
            [eacl.datahike.core :as datahike]
            [eacl.datahike.db :as ddb]
            [eacl.relationships.storage :as relationship-storage]
            [eacl.spicedb.consistency :as consistency])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]
           [java.util Date]))

(def schema
  "definition user {}
   definition document {
     relation reader: user
     permission view = reader
   }")

(def security-key "01234567890123456789012345678901")
(def user (eacl/spice-object :user "user"))
(def document (eacl/spice-object :document "document"))
(def relationship
  (eacl/->Relationship user :reader document))

(def ^:private source-lifecycle #uuid "b1d8b654-e230-5757-a529-da9c27e94649")

(defn- client
  ([conn]
   (client conn {}))
  ([conn options]
   (datahike/make-client
    conn
    (merge
     {:security-key security-key
      :source-lifecycle source-lifecycle
      :consistency-sync-timeout-ms 5}
     options))))

(defn- seed!
  [conn authorization]
  (eacl/write-schema! authorization schema)
  (d/transact conn [{:eacl/id "user"}
                    {:eacl/id "document"}]))

(defn- error-data
  [f]
  (try
    (f)
    nil
    (catch clojure.lang.ExceptionInfo error
      (ex-data error))))

(deftest durable-file-provider-restart-preserves-cursor-lineage-test
  (let [temp-dir
        (Files/createTempDirectory
         "eacl-datahike-cursor-restart-"
         (make-array FileAttribute 0))
        first-conn
        (datahike/create-conn
         nil
         {:store {:backend :file :path (str temp-dir "/db")}
          :keep-history? true})
        config (:config (d/db first-conn))
        first-client (client first-conn)
        document-2 (eacl/spice-object :document "document-2")
        relationship-2 (eacl/->Relationship user :reader document-2)
        query {:subject user
               :permission :view
               :resource/type :document
               :first 1}]
    (try
      (seed! first-conn first-client)
      (d/transact first-conn [{:eacl/id "document-2"}])
      (eacl/create-relationships!
       first-client [relationship relationship-2])
      (let [first-page (eacl/lookup-resources first-client query)
            oracle-stream
            (:data
             (eacl/lookup-resources
              first-client
              (assoc query
                     :first 10
                     :cache? false
                     :populate-cache? false)))]
        (d/release first-conn)
        (let [second-conn (d/connect config)]
          (try
            (contract/assert-cursor-source-transition!
             {:client (client second-conn)
              :query query
              :first-page first-page
              :oracle-stream oracle-stream
              :durability :durable})
            (finally
              (d/release second-conn)))))
      (finally
        (try (d/release first-conn) (catch Throwable _))
        (d/delete-database config)))))

(deftest readable-as-of-db-does-not-lift-a-newer-managed-entry-backward-test
  (let [conn (datahike/create-conn nil {:commit-graph? false
                                        :keep-history? true})
        authorization (client conn)]
    (try
      (seed! conn authorization)
      (let [old-token
            (:zed/token
             (eacl/create-relationship! authorization relationship))]
        (d/transact conn [{:eacl/id "newer-unrelated"}])
        (let [newer
              (eacl/check-permission authorization user :view document)
              older-request
              {:subject user
               :permission :view
               :resource document
               :consistency
               (consistency/at-exact-snapshot old-token)}
              older (eacl/check-permission authorization older-request)
              older-hit (eacl/check-permission authorization older-request)]
          (is (true? (:allowed? newer)))
          (is (false? (:cached? newer)))
          (is (true? (:allowed? older)))
          (is (false? (:cached? older))
              "managed values flow only toward causally later revisions")
          (is (true? (:cached? older-hit))
              "the repeated historical request uses its identical exact key")))
      (finally
        (d/release conn)))))

(deftest historical-bases-use-identical-exact-keys-only-test
  (let [conn (datahike/create-conn nil {:commit-graph? false
                                        :keep-history? true})
        authorization (client conn)]
    (try
      (seed! conn authorization)
      (let [older-token
            (:zed/token
             (eacl/create-relationship! authorization relationship))
            demand
            {:subject user
             :permission :view
             :resource document}
            older-demand
            (assoc demand :consistency
                   (consistency/at-exact-snapshot older-token))
            older (eacl/check-permission authorization older-demand)
            older-hit (eacl/check-permission authorization older-demand)
            after-older (datahike/cache-stats authorization)]
        (is (true? (:allowed? older)))
        (is (false? (:cached? older)))
        (is (true? (:cached? older-hit)))
        (d/transact conn [{:eacl/id "newer-unrelated"}])
        (let [newer-token
              (eacl/with-snapshot
                [snapshot (eacl/snapshot authorization)]
                (eacl/basis-token snapshot))
              newer-demand
              (assoc demand :consistency
                     (consistency/at-exact-snapshot newer-token))
              newer (eacl/check-permission authorization newer-demand)
              after-newer (datahike/cache-stats authorization)]
          (is (true? (:allowed? newer)))
          (is (false? (:cached? newer))
              "proof-equivalent historical bases never use the managed tier")
          (is (= (:managed-hits after-older)
                 (:managed-hits after-newer)))))
      (finally
        (d/release conn)))))

(deftest readable-as-of-db-misses-when-its-proof-differs-test
  (let [conn (datahike/create-conn nil {:commit-graph? false
                                        :keep-history? true})
        authorization (client conn)]
    (try
      (seed! conn authorization)
      (let [old-token
            (:zed/token
             (eacl/create-relationship! authorization relationship))]
        (eacl/delete-relationship! authorization relationship)
        (let [newer
              (eacl/check-permission authorization user :view document)
              older
              (eacl/check-permission
               authorization
               {:subject user
                :permission :view
                :resource document
                :consistency
                (consistency/at-exact-snapshot old-token)})]
          (is (false? (:allowed? newer)))
          (is (false? (:cached? newer)))
          (is (true? (:allowed? older)))
          (is (false? (:cached? older))
              "different complete AsOfDB proofs cannot lift")))
      (finally
        (d/release conn)))))

(deftest fully-consistent-cursors-never-resume-a-revoked-history-snapshot-test
  ;; A history store keeps the cursor's exact snapshot readable. Under full
  ;; consistency a continuation whose proof changed must fail rather than page
  ;; through grants that have since been revoked, in either direction.
  (let [conn (datahike/create-conn nil {:keep-history? true})
        authorization (client conn)
        users (mapv #(eacl/spice-object :user (str "user-" %)) (range 6))
        documents (mapv #(eacl/spice-object :document (str "document-" %)) (range 6))
        relationships (distinct
                       (concat (for [doc documents]
                                 (eacl/->Relationship (first users) :reader doc))
                               (for [reader users]
                                 (eacl/->Relationship reader :reader (first documents)))))
        resources {:subject (first users) :permission :view :resource/type :document
                   :consistency consistency/fully-consistent}
        subjects {:resource (first documents) :permission :view :subject/type :user
                  :consistency consistency/fully-consistent}]
    (try
      (eacl/write-schema! authorization schema)
      (d/transact conn (mapv (fn [{:keys [id]}] {:eacl/id id}) (concat users documents)))
      (eacl/create-relationships! authorization relationships)
      (let [pages (fn [lookup query]
                    (let [first-page (lookup authorization (assoc query :first 2))]
                      [first-page
                       (lookup authorization
                               (assoc query :first 2
                                      :after (get-in first-page [:page-info :end-cursor])))]))
            [_ second-resources] (pages eacl/lookup-resources resources)
            [_ second-subjects] (pages eacl/lookup-subjects subjects)
            continuations
            {:lookup-resources-after
             #(eacl/lookup-resources
               authorization
               (assoc resources :first 2
                      :after (get-in second-resources [:page-info :end-cursor])))
             :lookup-resources-before
             #(eacl/lookup-resources
               authorization
               (assoc resources :last 2
                      :before (get-in second-resources [:page-info :start-cursor])))
             :lookup-subjects-after
             #(eacl/lookup-subjects
               authorization
               (assoc subjects :first 2
                      :after (get-in second-subjects [:page-info :end-cursor])))}]
        (is (= 2 (count (:data second-resources))))
        (is (= 2 (count (:data second-subjects))))
        (eacl/delete-relationships! authorization relationships)
        (is (= [] (:data (eacl/lookup-resources authorization (assoc resources :first 10)))))
        (doseq [[label continue] continuations]
          (is (= :eacl.consistency/cursor-consistency-conflict
                 (:type (error-data continue)))
              label)))
      (finally (d/release conn)))))

(deftest map-can-rejects-malformed-consistency-test
  (let [conn (datahike/create-conn)
        authorization (client conn)
        _ (seed! conn authorization)
        error
        (error-data
         #(eacl/can?
           authorization
           {:subject user
            :permission :view
            :resource document
            :consistency false}))]
    (is (= :eacl/unsupported-consistency (:type error)))
    (is (false? (:consistency error)))))

(deftest explicit-cache-expiry-installs-a-fresh-lifecycle-test
  (let [conn (datahike/create-conn)
        authorization (client conn)]
    (seed! conn authorization)
    (eacl/create-relationship! authorization relationship)
    (is (true? (eacl/can? authorization user :view document)))
    (is (true? (eacl/can? authorization user :view document)))
    (let [before (datahike/cache-stats authorization)]
      (is (pos? (:exact-hits before)))
      (datahike/expire-cache! authorization)
      (is (true? (eacl/can? authorization user :view document)))
      (let [after (datahike/cache-stats authorization)]
        (is (= (inc (:expirations before)) (:expirations after)))
        (is (= (inc (:misses before)) (:misses after)))
        (is (= (:exact-hits before) (:exact-hits after)))))))

(deftest exact-commit-selection-performs-zero-branch-head-reads-test
  (let [conn (datahike/create-conn)
        authorization (client conn)]
    (try
      (seed! conn authorization)
      (eacl/create-relationship! authorization relationship)
      (let [token
            (eacl/with-snapshot [snapshot (eacl/snapshot authorization)]
              (eacl/basis-token snapshot))]
        (d/transact conn [{:eacl/id "newer-unrelated-value"}])
        (let [head-reads (atom 0)
              original-db d/db]
          (with-redefs [d/db (fn [connection]
                               (swap! head-reads inc)
                               (original-db connection))]
            (eacl/with-snapshot
              [snapshot
               (eacl/snapshot
                authorization
                (consistency/at-exact-snapshot token))]
              (is (true? (eacl/can? snapshot user :view document)))
              (is (zero? @head-reads)
                  "commit-locator selection and evaluation never read the branch head")))))
      (finally
        (d/release conn)))))

(deftest tiered-store-identity-is-portable-and-bounded-test
  (let [conn (datahike/create-conn)
        store-id (java.util.UUID/randomUUID)
        tiered-db
        (assoc-in
         (d/db conn)
         [:config :store]
         {:backend :tiered
          :id store-id
          :frontend-config
          {:backend :lmdb :id store-id :path "/not-an-identity"}
          :backend-config
          {:backend :s3 :id store-id :bucket "not-an-identity"}})]
    (try
      (is (= {:source-id
              {:store-backend :tiered :store-id (str store-id)}
              :branch :db}
             (datahike-backend/database-source-scope tiered-db)))
      (let [adapter
            (datahike-backend/basis-adapter
             tiered-db
             {:object-id->entid (fn [_ _] nil)
              :entid->object-id (fn [_ _] nil)})]
        (is (= {:backend :tiered :id (str store-id)}
               (get-in (backend/invoke adapter :snapshot-id)
                       [:database-id :store])))
        (is (nil? (get-in (backend/invoke adapter :snapshot-id)
                          [:database-id :store :frontend-config])))
        (is (nil? (get-in (backend/invoke adapter :snapshot-id)
                          [:database-id :store :backend-config]))))
      (finally
        (d/release conn)))))

(deftest schema-no-op-keeps-completed-cache-hot-test
  (let [conn (datahike/create-conn)
        authorization (client conn)]
    (seed! conn authorization)
    (eacl/create-relationship! authorization relationship)
    (is (true? (eacl/can? authorization user :view document)))
    (is (true? (eacl/can? authorization user :view document)))
    (let [before (datahike/cache-stats authorization)]
      (eacl/write-schema! authorization schema)
      (is (true? (eacl/can? authorization user :view document)))
      (let [after (datahike/cache-stats authorization)]
        (is (= (:expirations before) (:expirations after)))
        (is (= (:misses before) (:misses after)))
        (is (= (inc (:exact-hits before)) (:exact-hits after)))))))

(deftest current-cursor-pages-use-completed-cache-test
  (let [conn (datahike/create-conn)
        authorization (client conn)
        document-ids ["doc-a" "doc-b" "doc-c"]
        documents (mapv #(eacl/spice-object :document %) document-ids)
        relationships
        (mapv #(eacl/->Relationship user :reader %) documents)
        _ (eacl/write-schema! authorization schema)
        _ (d/transact conn
                      (mapv (fn [id] {:eacl/id id})
                            (into ["user"] document-ids)))
        _ (eacl/create-relationships! authorization relationships)
        query {:subject user
               :permission :view
               :resource/type :document
               :first 1}
        page-1 (eacl/lookup-resources authorization query)
        page-2-query
        (assoc query :after (get-in page-1 [:page-info :end-cursor]))
        page-2 (eacl/lookup-resources authorization page-2-query)
        page-2-hit (eacl/lookup-resources authorization page-2-query)
        previous-query
        (-> query
            (dissoc :first)
            (assoc :last 1
                   :before (get-in page-2 [:page-info :start-cursor])))
        previous-page
        (eacl/lookup-resources authorization previous-query)
        previous-hit
        (eacl/lookup-resources authorization previous-query)]
    (testing "Next/Previous oscillation reuses only completed internal answers"
      (is (= [(second documents)] (:data page-2)))
      (is (false? (:cached? page-2)))
      (is (true? (:cached? page-2-hit)))
      (is (= [(first documents)] (:data previous-page)))
      (is (false? (:cached? previous-page))
          "the first reverse request has its own direction and boundary key")
      (is (true? (:cached? previous-hit))
          "the repeated reverse request reuses its completed internal answer")
      (is (= (:cache-basis page-1) (:cache-basis previous-page)
             (:cache-basis previous-hit))
          "oscillation stays on the exact selected snapshot")
      (is (= (select-keys (:page-info page-1)
                          [:has-next-page? :has-previous-page?])
             (select-keys (:page-info previous-page)
                          [:has-next-page? :has-previous-page?])
             (select-keys (:page-info previous-hit)
                          [:has-next-page? :has-previous-page?])))
      (is (every? some?
                  [(get-in previous-page [:page-info :start-cursor])
                   (get-in previous-page [:page-info :end-cursor])
                   (get-in previous-hit [:page-info :start-cursor])
                   (get-in previous-hit [:page-info :end-cursor])])))
    (testing "changed proof falls back to the exact cursor snapshot"
      (eacl/delete-relationship! authorization (second relationships))
      (let [before (datahike/cache-stats authorization)
            historical-1
            (eacl/lookup-resources authorization page-2-query)
            historical-2
            (eacl/lookup-resources authorization page-2-query)
            after (datahike/cache-stats authorization)]
        (is (= [(second documents)] (:data historical-1)))
        (is (= (:data historical-1) (:data historical-2)))
        (is (true? (:cached? historical-1)))
        (is (true? (:cached? historical-2)))
        (is (= (:bypasses before) (:bypasses after))
            "exact replay uses only the matching immutable page/answer tier")))))

(deftest repeated-relationship-page-uses-completed-answer-cache-test
  (let [conn (datahike/create-conn)
        authorization (client conn)
        _ (seed! conn authorization)
        document-2 (eacl/spice-object :document "document-2")
        relationship-2 (eacl/->Relationship user :reader document-2)
        _ (d/transact conn [{:eacl/id "document-2"}])
        _ (eacl/create-relationships!
           authorization [relationship relationship-2])
        query {:subject/type :user
               :subject/id "user"
               :resource/type :document
               :resource/relation :reader
               :first 1}
        first-page (eacl/read-relationships authorization query)
        next-query
        (assoc query :after (get-in first-page [:page-info :end-cursor]))
        second-page (eacl/read-relationships authorization next-query)
        repeated-first-page
        (eacl/read-relationships authorization query)
        repeated-second-page
        (eacl/read-relationships authorization next-query)
        bypassed-page
        (eacl/read-relationships authorization (assoc query :cache? false))]
    (is (= #{relationship relationship-2}
           (set (concat (:data first-page) (:data second-page)))))
    (is (false? (:cached? first-page)))
    (is (false? (:cached? second-page)))
    (is (= (:data first-page) (:data repeated-first-page)))
    (is (= (:data second-page) (:data repeated-second-page)))
    (is (true? (:cached? repeated-first-page)))
    (is (true? (:cached? repeated-second-page)))
    (is (= (:data first-page) (:data bypassed-page)))
    (is (false? (:cached? bypassed-page)))))

(deftest per-request-cache-bypass-covers-public-read-shapes-test
  (let [conn (datahike/create-conn)
        authorization (client conn)
        _ (seed! conn authorization)
        _ (eacl/create-relationship! authorization relationship)
        before (datahike/cache-stats authorization)
        resources {:subject user
                   :permission :view
                   :resource/type :document
                   :first 10
                   :cache? false}
        subjects {:resource document
                  :permission :view
                  :subject/type :user
                  :first 10
                  :cache? false}
        resource-count (dissoc resources :first)
        subject-count (dissoc subjects :first)]
    (with-redefs [cache/resolve-basis!
                  (fn [& _]
                    (throw
                     (ex-info "cache resolution must be unreachable" {})))]
      (dotimes [_ 2]
        (is (true?
             (eacl/can? authorization
                        {:subject user
                         :permission :view
                         :resource document
                         :cache? false})))
        (is (false? (:cached?
                     (eacl/lookup-resources authorization resources))))
        (is (false? (:cached?
                     (eacl/lookup-subjects authorization subjects))))
        (is (false? (:cached?
                     (eacl/count-resources authorization resource-count))))
        (is (false? (:cached?
                     (eacl/count-subjects authorization subject-count))))))
    (is (= 1
           (count
            (:data
             (eacl/read-relationships
              authorization
              {:resource/type :document
               :first 10
               :cache? false})))))
    (is (= :eacl/invalid-request
           (:type
            (error-data
             #(eacl/can? authorization
                         {:subject user
                          :permission :view
                          :resource document
                          :cache? :invalid})))))
    (let [after (datahike/cache-stats authorization)]
      (is (= (+ 11 (:bypasses before)) (:bypasses after))
          "five permission shapes twice plus one relationship page bypass")
      (doseq [metric [:exact-hits :managed-hits :misses :puts]]
        (is (= (metric before) (metric after))
            (str metric " must not change during request bypass"))))))

(deftest branch-refresh-exact-and-force-rewind-test
  (let [conn (datahike/create-conn)
        authorization (client conn)
        _ (seed! conn authorization)
        pre-write (d/db conn)
        token
        (:zed/token
         (eacl/create-relationship! authorization relationship))]
    (is (true?
         (eacl/can?
          authorization user :view document
          (consistency/at-least-as-fresh token))))
    (eacl/delete-relationship! authorization relationship)
    (testing "retained commit reconstruction recovers the exact graph"
      (let [before (datahike/cache-stats authorization)]
        (is (true?
             (eacl/can?
              authorization user :view document
              (consistency/at-exact-snapshot token))))
        (is (true?
             (eacl/can?
              authorization user :view document
              (consistency/at-exact-snapshot token))))
        (let [after (datahike/cache-stats authorization)]
          (is (= (:bypasses before) (:bypasses after)))
          (is (= (+ 2 (:exact-hits before))
                 (:exact-hits after))
              "exact requests reuse only the identical retained snapshot"))))
    (testing "force-moving the branch to a predecessor cannot pass by max-tx"
      (d/force-branch!
       pre-write
       :db
       #{(get-in pre-write [:meta :datahike/commit-id])})
      ;; force-branch! deliberately makes existing writer connections stale.
      ;; Reconnect before advancing the replacement history.
      (d/release conn)
      (let [rewound-conn (d/connect (:config pre-write))
            rewound-authorization
            (client rewound-conn
                    {:source-lifecycle
                     #uuid "11679037-e6ac-5d35-87a2-bf53694dbb41"})]
        (d/transact rewound-conn [{:eacl/id "unrelated"}])
        (is (= :eacl.consistency/incomparable-scope
               (:type
                (error-data
                 #(eacl/can?
                   rewound-authorization
                   user
                   :view
                   document
                   (consistency/at-least-as-fresh token))))))))))

(deftest configuration-specific-head-and-history-capabilities-test
  (let [conn (datahike/create-conn)
        authorization (client conn)
        basis-source (:source authorization)]
    (is (contains? (get (source/capabilities basis-source) :consistency)
                   :fully-consistent))
    (is (contains? (get (source/capabilities basis-source) :consistency)
                   :at-exact-snapshot))
    (is (true? (get-in (d/db conn) [:config :keep-history?])))
    (is (source/supports? basis-source :snapshots :durable-history))
    (is (source/supports? basis-source :snapshots :conditional-exact))
    (let [streaming-db
          (assoc-in (d/db conn)
                    [:config :writer]
                    {:backend :stream})]
      (is (not
           (contains?
            (get
             (source/capabilities
              (datahike-backend/source
               (reify clojure.lang.IDeref
                 (deref [_] streaming-db))
               (:runtime authorization)))
             :consistency)
            :fully-consistent)))))
  (let [conn
        (datahike/create-conn
         nil
         {:commit-graph? false
          :keep-history? false})
        authorization (client conn)
        adapter
        (datahike-backend/basis-adapter
         (d/db conn)
         (select-keys (:runtime authorization)
                      datahike-backend/adapter-config-keys))
        basis-source (:source authorization)]
    (is (not
         (contains? (get (source/capabilities basis-source) :consistency)
                    :at-exact-snapshot)))
    (is (not (backend/supports? adapter :snapshots :exact)))
    (is (not (source/supports? basis-source :snapshots :durable-history)))
    (is (not (source/supports? basis-source :snapshots :conditional-exact)))))

(deftest reader-branch-and-merge-metadata-test
  (let [writer-conn (datahike/create-conn)
        config (:config (d/db writer-conn))
        reader-conn (d/connect config)
        writer (client writer-conn)
        reader (client reader-conn)
        _ (seed! writer-conn writer)
        token
        (:zed/token
         (eacl/create-relationship! writer relationship))]
    (testing "another direct-store connection refreshes to the token anchor"
      (is (true?
           (eacl/can?
            reader user :view document
            (consistency/at-least-as-fresh token)))))
    (d/branch! writer-conn :db :feature)
    (let [feature-conn
          (d/connect (assoc config :branch :feature))
          feature (client feature-conn)
          feature-commit
          (str
           (get-in (d/db feature-conn)
                   [:meta :datahike/commit-id]))]
      (testing "branch scope is authenticated even when the initial commit is shared"
        (is (= :eacl.consistency/incomparable-scope
               (:type
                (error-data
                 #(eacl/can?
                   feature user :view document
                   (consistency/at-least-as-fresh token)))))))
      (d/merge-db
       writer-conn
       #{:feature}
       [{:db/id -1 :db/doc "unrelated merge metadata"}])
      (let [adapter
            (datahike-backend/basis-adapter
             (d/db writer-conn)
             (select-keys (:runtime writer)
                          datahike-backend/adapter-config-keys))]
        (is (= [feature-commit]
               (:parent-commit-ids (backend/state adapter)))))
      (d/release feature-conn))
    (d/release reader-conn)
    (d/release writer-conn)))

(deftest ordered-generations-track-only-supported-mutations-test
  (let [conn (datahike/create-conn)
        authorization
        (datahike/make-client
         conn
         {:security-key security-key})
        _ (seed! conn authorization)
        _ (eacl/create-relationship! authorization relationship)
        before-adapter
        (datahike-backend/basis-adapter
         (d/db conn)
         (select-keys (:runtime authorization)
                      datahike-backend/adapter-config-keys))
        relation-id
        (:relation-id
         (first
          (backend/invoke
           before-adapter :relation-defs :document :reader)))
        before-proof
        (backend/invoke before-adapter :proof-frame [relation-id])
        document-eid
        (ddb/entid (d/db conn) [:eacl/id "document"])]
    (is (= relation-id (ffirst before-proof)))
    (let [reverse
          (first
           (ddb/eavt-datoms
            (d/db conn)
            document-eid
            relationship-storage/reverse-attribute))]
      (d/transact
       conn
       [[:db/retract
         document-eid
         relationship-storage/reverse-attribute
         (vec (:v reverse))]])
      (let [half-proof
            (backend/invoke
             (datahike-backend/basis-adapter
              (d/db conn)
              (select-keys (:runtime authorization)
                           datahike-backend/adapter-config-keys))
             :proof-frame
             [relation-id])]
        (is (= before-proof half-proof)
            "unsupported raw mutation does not claim managed coherence"))
      (eacl/write-relationship!
       authorization
       {:operation :touch
        :subject user
        :relation :reader
        :resource document})
      (let [after-proof
            (backend/invoke
             (datahike-backend/basis-adapter
              (d/db conn)
              (select-keys (:runtime authorization)
                           datahike-backend/adapter-config-keys))
             :proof-frame
             [relation-id])]
        (is (< (second (first before-proof))
               (second (first after-proof)))
            "the supported repair advances the committed relation generation")))
    (d/release conn)))

(deftest temporal-fallback-and-commit-garbage-collection-test
  (testing "history can reconstruct exact state when the commit graph is off"
    (let [conn
          (datahike/create-conn
           nil
           {:commit-graph? false
            :keep-history? true})
          authorization (client conn)
          _ (seed! conn authorization)
          token
          (:zed/token
           (eacl/create-relationship! authorization relationship))]
      (eacl/delete-relationship! authorization relationship)
      (is (true?
           (eacl/can?
            authorization user :view document
            (consistency/at-exact-snapshot token))))
      (d/release conn)))
  (testing "temporal history reconstructs exact state after commit cutoff GC"
    ;; Datahike 0.8.1759's in-memory konserve backend cannot mark its
    ;; persistent-set roots (`:flush-before-marking`). Exercise the public GC
    ;; contract on the file backend, where the persisted roots are flushable.
    (let [temp-dir
          (Files/createTempDirectory
           "eacl-datahike-gc-"
           (make-array FileAttribute 0))
          conn
          (datahike/create-conn
           nil
           {:store {:backend :file
                    :path (str temp-dir "/db")}
            :keep-history? true})
          config (:config (d/db conn))
          authorization (client conn {:cache cache/no-cache})
          _ (seed! conn authorization)
          token
          (:zed/token
           (eacl/create-relationship! authorization relationship))]
      (try
        (eacl/delete-relationship! authorization relationship)
        (is (true?
             (eacl/can?
              authorization user :view document
              (consistency/at-exact-snapshot token))))
        @(d/gc-storage conn (Date. (+ 1000 (System/currentTimeMillis))))
        (is (true?
             (eacl/can?
              authorization user :view document
              (consistency/at-exact-snapshot token)))
            "temporal d/as-of is durable even when the named commit is gone")
        (is (false?
             (eacl/can?
              authorization user :view document
              (consistency/at-least-as-fresh token))))
        (finally
          (d/release conn)
          (d/delete-database config)))))
  (testing "history-disabled collected commits are genuinely unavailable"
    (let [temp-dir
          (Files/createTempDirectory
           "eacl-datahike-gc-no-history-"
           (make-array FileAttribute 0))
          conn
          (datahike/create-conn
           nil
           {:store {:backend :file
                    :path (str temp-dir "/db")}
            :keep-history? false})
          config (:config (d/db conn))
          authorization (client conn {:cache cache/no-cache})
          _ (seed! conn authorization)
          token
          (:zed/token
           (eacl/create-relationship! authorization relationship))]
      (try
        (eacl/delete-relationship! authorization relationship)
        @(d/gc-storage conn (Date. (+ 1000 (System/currentTimeMillis))))
        (is (= :eacl.consistency/exact-snapshot-unavailable
               (:type
                (error-data
                 #(eacl/can?
                   authorization user :view document
                   (consistency/at-exact-snapshot token))))))
        (finally
          (d/release conn)
          (d/delete-database config))))))

(deftest relationship-cursor-current-recovery-test
  (let [conn (datahike/create-conn)
        authorization (client conn)
        _ (eacl/write-schema! authorization schema)
        _ (d/transact conn [{:eacl/id "user"}
                            {:eacl/id "doc-a"}
                            {:eacl/id "doc-b"}
                            {:eacl/id "doc-c"}])
        documents
        (mapv #(eacl/spice-object :document %)
              ["doc-a" "doc-b" "doc-c"])
        relationships
        (mapv #(eacl/->Relationship user :reader %) documents)
        _ (doseq [value relationships]
            (eacl/create-relationship! authorization value))
        query {:subject/type :user :subject/id "user" :first 1}
        page-1 (eacl/read-relationships authorization query)
        cursor (get-in page-1 [:page-info :end-cursor])
        cursor-data
        (datahike/token->cursor cursor (:runtime authorization))]
    (try
      (d/transact conn [{:eacl/id "unrelated-cursor-churn"}])
      (testing "an exact-proof relationship cursor falls back to its commit"
        (let [page-2
              (eacl/read-relationships
               authorization
               (assoc query :after cursor))
              exact-cursor-data
              (datahike/token->cursor
               (get-in page-2 [:page-info :end-cursor])
               (:runtime authorization))]
          (is (= [(second relationships)] (:data page-2)))
          (is (= (get-in cursor-data [:graph-head :exact-locator])
                 (get-in exact-cursor-data [:graph-head :exact-locator])))))
      (let [fresh-page-1
            (eacl/read-relationships authorization query)
            fresh-cursor
            (get-in fresh-page-1 [:page-info :end-cursor])
            delete-token
            (:zed/token
             (eacl/delete-relationship!
              authorization
              (second relationships)))]
        (testing "a relationship change retains the exact cursor commit"
          (let [page
                (eacl/read-relationships
                 authorization
                 (assoc query :after fresh-cursor))]
            (is (= [(second relationships)] (:data page)))))
        (testing "a changed consistency contract is a different query scope"
          (is (= :eacl.pagination/invalid-cursor
                 (:type
                  (error-data
                   #(eacl/read-relationships
                     authorization
                     (assoc
                      query
                      :after fresh-cursor
                      :consistency
                      (consistency/at-least-as-fresh
                       delete-token)))))))))
      (finally
        (d/release conn)))))

(deftest temporal-fallback-adapter-keeps-its-source-identity-test
  ;; Regression: `AsOfDB` carries only its origin and time point as record
  ;; fields, so every config read must go through Datahike's database
  ;; protocol. Before the fix the exact adapter selected through the
  ;; temporal fallback reported {:store {:id ""}} as its database id, lost
  ;; :fully-consistent from its capabilities (its writer looked foreign),
  ;; and therefore minted an exact-snapshot proof digest that could not
  ;; equal the live one.
  (let [conn (datahike/create-conn nil {:commit-graph? false :keep-history? true})
        authorization (client conn)
        _ (seed! conn authorization)
        _ (eacl/create-relationship! authorization relationship)
        exact-revision (:max-tx (d/db conn))
        _ (eacl/delete-relationship! authorization relationship)
        basis-source (:source authorization)
        live-basis (source/acquire! basis-source :current)
        exact-basis (source/acquire!
                     basis-source :exact
                     {:revision exact-revision :exact-locator nil}
                     1000)]
    (try
      (let [live (source/adapter live-basis)
            exact (source/adapter exact-basis)]
        (is (not= (:basis-t (backend/invoke live :snapshot-id))
                  (:basis-t (backend/invoke exact :snapshot-id))))
        (is (= (dissoc (backend/invoke live :snapshot-id) :basis-t)
               (dissoc (backend/invoke exact :snapshot-id) :basis-t))
            "the wrapper reports its origin's store identity and attribute representation")
        (is (= (:consistency (backend/capabilities live))
               (:consistency (backend/capabilities exact)))
            "the wrapper advertises the same consistency capabilities")
        (is (= (select-keys (source/semantic-identity live-basis)
                            [:source-id :branch :source-lifecycle])
               (select-keys (source/semantic-identity exact-basis)
                            [:source-id :branch :source-lifecycle])))
        (is (= [:backend :id]
               (sort (keys (get-in (backend/invoke exact :snapshot-id)
                                   [:database-id :store]))))
            "the store identity carries only backend and id, never connection configuration"))
      (finally
        (source/release! exact-basis)
        (source/release! live-basis)
        (d/release conn)))))

;; --- 2026-08-16 exact-cache review ------------------------------------------

(deftest relation-root-tree-expansion-observes-relationship-writes-test
  ;; A relation root reads that relation's relationships, but no permission
  ;; path names it. When the dependency closure missed it, the managed
  ;; cross-snapshot tier proved a stale tree equal at every later snapshot.
  (let [conn (datahike/create-conn)
        authorization (client conn)
        second-reader (eacl/spice-object :user "second-reader")
        leaf-subject-ids
        (fn [tree]
          (let [ids (atom #{})]
            (clojure.walk/postwalk
             (fn [node]
               (when (and (map? node) (contains? node :subjects))
                 (swap! ids into (map :id (:subjects node))))
               node)
             tree)
            @ids))]
    (try
      (seed! conn authorization)
      (d/transact conn [{:eacl/id "second-reader"}])
      (eacl/create-relationship! authorization relationship)
      (doseq [root [:reader :view]]
        (testing (str "root " root)
          (is (= #{"user"}
                 (leaf-subject-ids
                  (:tree-root
                   (eacl/expand-permission-tree
                    authorization
                    {:resource document :permission root})))))
          (eacl/create-relationship!
           authorization
           (eacl/->Relationship second-reader :reader document))
          (is (= #{"user" "second-reader"}
                 (leaf-subject-ids
                  (:tree-root
                   (eacl/expand-permission-tree
                    authorization
                    {:resource document :permission root}))))
              "a cached tree must not survive a write it reports")
          (eacl/delete-relationship!
           authorization
           (eacl/->Relationship second-reader :reader document))))
      (finally (d/release conn)))))

(deftest future-datahike-revision-is-unavailable-without-blocking-test
  ;; Datahike has no `d/sync` (replikativ/datahike#958), so the only ways to
  ;; wait for an unobserved revision are unbounded polling or a fixed N-second
  ;; timeout, and neither distinguishes a revision that is late from one that
  ;; will never arrive. Exact selection therefore reports a locally future
  ;; revision as unavailable immediately and leaves the deadline to the caller.
  (let [conn (datahike/create-conn nil {:keep-history? true})
        authorization (client conn)]
    (try
      (seed! conn authorization)
      (eacl/create-relationship! authorization relationship)
      (let [db (d/db conn)
            basis-source (:source authorization)
            future-revision (+ 1000 (:max-tx db))
            started (System/nanoTime)
            failure (error-data
                     #(source/acquire!
                       basis-source :exact
                       {:revision future-revision :exact-locator nil}
                       30000))
            elapsed-ms (quot (- (System/nanoTime) started) 1000000)]
        (is (= :eacl.consistency/exact-snapshot-unavailable
               (:eacl/error failure))
            "a revision the local value has not observed is unavailable")
        (is (< elapsed-ms 1000)
            "selection must not spend the caller's timeout waiting for it"))
      (testing "retained history at or below the local head still resolves"
        (let [db (d/db conn)
              selected (source/acquire!
                        (:source authorization) :exact
                        {:revision (:max-tx db) :exact-locator nil}
                        30000)]
          (try
            (is (some? (source/adapter selected)))
            (finally
              (source/release! selected)))))
      (finally (d/release conn)))))
