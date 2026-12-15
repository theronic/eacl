(ns eacl.client.orchestration
  "One shared client orchestration over the v8 backend SPI
  (backend-unification, D-7).

  The nine public operations, snapshot-context assembly, cursor plumbing,
  cache wiring, filter validation, and integrity reporting live here once,
  parameterized by a backend `api` map. Backend modules contribute only
  genuinely backend-specific code through that map:

    :backend-id                 keyword, e.g. :datascript
    :db                         (fn [conn] db) - current immutable value
    :entid                      (fn [db lookup-ref-or-eid] eid-or-nil)
    :default-entid->object-id   (fn [db eid] external-id-or-nil)
    :basis-adapter              (fn [db closed-config] v8 basis adapter)
    :basis-adapter-config-keys  closed set of conversion/configuration keys
    :source                     (fn [conn opts] long-lived basis source)
    :db-native-revision         (fn [db] committed native revision map)
    :native-source-id           optional (fn [conn] stable source identity)
    :prepared-native-source-id-key optional private config key populated by
                                  a backend bootstrap wrapper
    :relationship-retraction-count (fn [db tx-data] n)
    :qualified-plan             (fn [db entries app-datoms source-scope] plan)
    :schema  {:read-schema    (fn [db] ...)
              :write-schema!  (fn [conn schema-string opts] ...)}
    :transact!                  (fn [conn native-tx] tx-report)
    :impl    {:validate-relationship-operation! (fn [operation])
              :relationship-relation-id         (fn [db relationship])
              :tx-update-relationship           (fn [db update])
              :tx-delete-object                 (fn [db object-eid])
              :affected-relation-ids            (fn [tx-data])
              :read-relationships               (fn [db query kernel])}
    :extra-client-opt-keys      set of documented per-backend extension
                                option keys accepted by make-client"
  (:require [clojure.set :as set]
            [com.rpl.specter :as S]
            [eacl.authorization.batch :as batch]
            [eacl.authorization.clock :as authorization-clock]
            [eacl.authorization.context :as caveat-context]
            [eacl.authorization.evidence :as evidence]
            [eacl.authorization.qualification :as qualification]
            [eacl.authorization.qualifier-cache :as qualifier-cache]
            [eacl.authorization.temporal :as temporal]
            [eacl.authorization.result :as authorization-result]
            [eacl.authorization.filters :as authorization-filters]
            [eacl.backend.source :as source]
            [eacl.backend.v8 :as backend]
            [eacl.backend.writer :as backend-writer]
            [eacl.cache :as cache]
            [eacl.cache.derived-schema :as derived-schema]
            [eacl.cache-identity :as cache-identity]
            [eacl.causal-token :as causal-token]
            [eacl.caveats.evaluator :as caveat-evaluator]
            [eacl.schema.qualification-admission :as qualification-admission]
            [eacl.relationships.inspection :as inspection]
            [eacl.schema.expression :as expression]
            [eacl.schema.expression-resolver :as expression-resolver]
            [eacl.consistency :as consistency-v3]
            [eacl.continuation :as continuation]
            [eacl.cursor :as cursor]
            [eacl.core :as eacl :refer [IAuthorizationReader
                                        IAuthorizationWriter
                                        IRelationshipPreparation
                                        IRelationshipPlanning
                                        IBatchedAuthorization
                                        ISnapshotSource
                                        IAuthorizationSnapshot
                                        ISpeculativeAuthorization
                                        spice-object
                                        ->Relationship
                                        ->RelationshipUpdate]]
            [eacl.engine.physical :as physical]
            [eacl.engine.v8 :as engine]
            [eacl.engine.sealed-plan :as sealed-plan]
            [eacl.engine.scan-cache :as scan-cache]
            [eacl.client.lookahead :as lookahead]
            [eacl.client.range-reuse :as range-reuse]
            [eacl.execution :as execution]
            [eacl.permission-tree :as permission-tree]
            [eacl.proof-frame :as proof-frame]
            #?(:clj
               [eacl.formal.production-kernel :as production-kernel]
               :cljs
               [eacl.formal.production-kernel-cljs :as production-kernel])
            [eacl.relay :as relay]
            [eacl.relationships.filters :as relationship-filters]
            [eacl.relationships.mutations :as relationship-mutations]
            [eacl.relationships.staged :as qualified-writes]
            [eacl.relationships.storage :as relationship-storage]
            [eacl.request.context :as request-context]
            [eacl.request.counters :as request-counters]
            [eacl.schema.errors :as schema-errors]
            [eacl.schema.expression-persistence :as expression-persistence]
            [eacl.schema.expression-policy :as expression-policy]
            [eacl.relationships.safe-retraction :as safe-retraction]
            [eacl.schema.wildcard :as wildcard]
            [eacl.secure-format :as secure]
            [eacl.uuid :as uuid]
            [eacl.security.configuration :as security-config]
            [eacl.security.retention :as retention]
            [eacl.subproblem-cache :as subproblem]
            [eacl.spicedb.parser :as schema-parser]
            [eacl.spicedb.consistency :as consistency]))

(declare request-cache-controls
         speculative-with-snapshot
         speculative-with-schema-snapshot
         snapshot-tx-relationship
         snapshot-tx-relationships
         attach-runtime-cache-lifecycle)

(def ^:dynamic *qualified-authorization-enabled?*
  "V8 qualified serving. The legacy binding is retained for compatibility
   qualification; public clients use the activated semantic epoch."
  true)

(defn- qualification-options [opts]
  (when *qualified-authorization-enabled?*
    {:time (:evaluation-time-ms opts)
     :prepared-context (::caveat-context opts)
     :evaluator (:caveat-evaluator opts)
     :cache (when (not (false? (:completed-cache-request? opts))) (:qualifier-decode-cache opts))
     :populate-cache? (:populate-cache-request? opts true)}))

(def ^:dynamic *operator-expression-writes-enabled?*
  "Public schema-write gate for intersection or exclusion expressions.
  Union-only schemas never consult this value. Dynamic binding remains
  available for release-gate regression tests."
  true)

(def completed-cache-value-abi
  "Narrow ABI for values stored in the completed answer cache. Version 2
  retires every pre-compatibility scalar/page entry: old values miss and are
  recomputed without a durable-data migration or a value-shape exception."
  2)

(defn- operator-expression-node?
  "Recognizes an actual intersection/exclusion operation in a schema parse
  tree. The parser emits one-child wrapper nodes with these tags for every
  permission expression, so the tag alone is deliberately insufficient."
  [parse-tree]
  (loop [pending [parse-tree]]
    (if-let [node (peek pending)]
      (let [pending (pop pending)]
        (if (vector? node)
          (if (and (contains? #{:intersect-expr :exclusion-expr}
                              (first node))
                   (< 2 (count node)))
            true
            (recur (into pending (filter vector?) (next node))))
          (recur pending)))
      false)))

(defn- require-operator-expression-writes-enabled!
  [schema-string]
  (when (and (not *operator-expression-writes-enabled?*)
             (operator-expression-node?
              (schema-parser/parse-schema schema-string)))
    (throw
     (ex-info
      "Public operator-expression schema writes are disabled by the pre-release gate."
      {:type :eacl.schema/operator-expression-writes-disabled
       :eacl/error :eacl.schema/operator-expression-writes-disabled}))))

(defn- ensure-execution-contract
  [opts operation request]
  (when (#{:lookup-resources :lookup-subjects :count-resources :count-subjects} operation)
    (authorization-result/result-policy request))
  (let [context (get request :caveat-context {})
        prepared (::caveat-context opts)
        opts (if (caveat-context/prepared-for? prepared context)
               opts
               (assoc opts ::caveat-context (caveat-context/prepare context)))
        opts
        ;; The public operation name for observation only: `:request-operation`
        ;; is reserved for batch endpoints and changes scalar decision keys.
        (cond-> (assoc opts ::observed-operation operation)
          (not (contains? opts :evaluation-time-ms))
          (assoc :evaluation-time-ms ((or (::evaluation-clock opts) authorization-clock/system-clock)))
          (nil? (:cache-lifecycle opts))
          (assoc :cache-lifecycle
                 (cache/capture-cache-lifecycle
                  (:basis-cache-store opts))))]
    (assoc opts :execution-contract
           (if-let [contract (:execution-contract opts)]
             (execution/refine contract opts operation request)
             (execution/normalize opts operation request)))))

(defn- refresh-runtime-lifecycle-options
  [opts]
  (if-let [state (:runtime-lifecycle-state opts)]
    (attach-runtime-cache-lifecycle opts @state)
    opts))

(defn- transform-frontier
  [f frontier]
  (if (= :exhausted frontier)
    frontier
    (f frontier)))

(defn ^:no-doc public-id-present?
  "True for every admitted public ID, including boolean false.

  Public object validation rejects nil, not false. Keeping this predicate
  named prevents cursor and relationship-filter paths from drifting back to
  Clojure truthiness and treating a valid external identity as omission."
  [value]
  (some? value))

(defn default-internal-cursor->spice
  [db {:keys [entid->object-id]} cursor]
  (when cursor
    (cond
      (= 3 (:v cursor))
      (cond-> cursor
        (public-id-present? (:subject cursor)) (update :subject #(entid->object-id db %))
        (public-id-present? (:resource cursor)) (update :resource #(entid->object-id db %)))

      (= 2 (:v cursor))
      (cond-> cursor
        (public-id-present? (:e cursor)) (update :e #(entid->object-id db %))
        (:p cursor) (update :p
                            (fn [p]
                              (into {}
                                    (map (fn [[k v]]
                                           [k (transform-frontier
                                               #(entid->object-id db %)
                                               v)]))
                                    p))))
      :else
      (cond
        (:resource cursor) (S/transform [:resource :id] #(entid->object-id db %) cursor)
        (:subject cursor) (S/transform [:subject :id] #(entid->object-id db %) cursor)))))

(defn default-spice-cursor->internal
  [db {:keys [object-id->entid]} cursor]
  (when cursor
    (cond
      (= 3 (:v cursor))
      (cond-> cursor
        (public-id-present? (:subject cursor)) (update :subject #(object-id->entid db %))
        (public-id-present? (:resource cursor)) (update :resource #(object-id->entid db %)))

      (= 2 (:v cursor))
      (cond-> cursor
        (public-id-present? (:e cursor)) (update :e #(object-id->entid db %))
        (:p cursor) (update :p
                            (fn [p]
                              (into {}
                                    (map (fn [[k v]]
                                           [k (transform-frontier
                                               #(object-id->entid db %)
                                               v)]))
                                    p))))
      :else
      (cond
        (:resource cursor) (S/transform [:resource :id] #(object-id->entid db %) cursor)
        (:subject cursor) (S/transform [:subject :id] #(object-id->entid db %) cursor)))))

(defn- adapter-semantic-identity
  [adapter scope lifecycle]
  (let [scope (select-keys scope [:source-id :branch])
        revision (consistency-v3/native-revision adapter)
        snapshot-id (backend/invoke adapter :snapshot-id)]
    {:backend (backend/backend-id adapter)
     :source-id (:source-id scope)
     :branch (:branch scope)
     :source-lifecycle lifecycle
     :basis-kind (backend/basis-kind adapter)
     :revision (:revision revision)
     :exact-locator (:exact-locator revision)
     :backend-snapshot-id snapshot-id}))

(defn- release-selected-after-error!
  "Closes ownership that was transferred into orchestration before propagating
  a context-construction failure. A failed cleanup is classified explicitly
  and retains the original failure as data."
  [selected error]
  (when selected
    (try
      (source/release! selected)
      (catch #?(:clj Throwable :cljs :default) release-error
        (throw
         (ex-info
          "Request context construction failed and snapshot cleanup also failed."
          {:type :eacl/snapshot-release-failed
           :eacl/error :eacl/snapshot-release-failed
           :context-error (ex-data error)}
          release-error)))))
  (throw error))

(defn- select-request-basis
  [_api source opts consistency-value]
  (loop [opts (refresh-runtime-lifecycle-options opts)]
    (let [contract (:execution-contract opts)
          _ (execution/check! contract :consistency-selection)
          selection-options
          {:format-options (:zed-token-format-options opts)
           :decision-kernel (:decision-kernel opts)
           :issue-token? false
           :selection-check!
           (when contract
             (fn [phase]
               (execution/check! contract phase)))
           :timeout-ms
           (if contract
             (min (:consistency-sync-timeout-ms opts)
                  (execution/remaining-millis contract))
             (:consistency-sync-timeout-ms opts))}
          selection
          (consistency-v3/select
           source consistency-value selection-options)
          adapter (:adapter selection)
          selected (:selected-snapshot selection)
          outcome
          (try
            (execution/check! contract :consistency-selected)
            (let [semantic-identity (source/semantic-identity selected)
                  captured-lifecycle (:runtime-cache-lifecycle opts)
                  current-lifecycle
                  (some-> (:runtime-lifecycle-state opts) deref)
                  source-replaced?
                  (and current-lifecycle
                       (not
                        (identical?
                         (:source-incarnation captured-lifecycle)
                         (:source-incarnation current-lifecycle))))]
              (if (or source-replaced?
                      (not= (:source-lifecycle opts)
                            (:source-lifecycle semantic-identity)))
                {:retry? true}
                (let [;; Cache class follows the immutable value, not the
                      ;; route used to select it. An ordinary value loaded by
                      ;; exact locator may use proof-backed lifting; an as-of
                      ;; value is exact-basis only.
                      historical-basis?
                      (= :as-of (:basis-kind semantic-identity))
                      completed-cache?
                      (:completed-cache-request? opts)]
                  {:adapter adapter
                   :db (:db (backend/state adapter))
                   :selection selection
                   :selected-snapshot selected
                   :semantic-identity semantic-identity
                   :execution-constraints
                   (source/execution-constraints source)
                   :historical-basis? historical-basis?
                   :maximum-snapshot-retention-ms
                   (:maximum-snapshot-retention-ms opts)
                   :completed-cache? completed-cache?
                   :runtime-options opts})))
            (catch #?(:clj Throwable :cljs :default) error
              (release-selected-after-error! selected error)))]
      (if (:retry? outcome)
        (do
          ;; Expiry won the interval between the request's cache capture and
          ;; the source's semantic-identity capture. Release this candidate
          ;; and retry with one newly captured outer lifecycle; never pair an
          ;; L0 cache child with an L1 source identity.
          (source/release! selected)
          (recur (refresh-runtime-lifecycle-options opts)))
        outcome))))

(defn- selected-context
  [api source opts consistency-value]
  (let [{:keys [adapter selected-snapshot semantic-identity selection
                historical-basis? completed-cache? runtime-options]}
        (select-request-basis api source opts consistency-value)
        runtime
        (assoc runtime-options
               ::selection selection
               ::historical-basis? historical-basis?
               ::completed-cache? completed-cache?)]
    (request-context/make-context
     {:runtime runtime
      :adapter adapter
      :selected-snapshot selected-snapshot
      :basis-identity semantic-identity
      :contract (:execution-contract runtime)
      :caveat-context (::caveat-context runtime)
      :qualification-options (qualification-options runtime)
      :derived-registry (:derived-schema-caches runtime)
      :counter-ledger (:request-counter-ledger runtime)
      :proof-diagnostic-fn
      (when (:completed-cache-request? runtime)
        (fn [diagnostic]
          (cache/record-proof-diagnostic!
           (:basis-cache-store runtime)
           diagnostic)))})))

(defn- with-selected-basis
  [api source opts consistency-value f]
  (let [basis (select-request-basis api source opts consistency-value)]
    (try
      (f basis)
      (finally
        (when-let [selected (:selected-snapshot basis)]
          (source/release! selected))))))

(defn- observe-request
  "Runs `thunk` and delivers the request's exact mandatory meters to the
  configured observer once, on success or failure; the observer can neither
  change the outcome nor fail the request."
  [observer opts ledger thunk]
  (let [started (execution/now-nanos)
        before (request-counters/snapshot ledger)
        deliver! (fn [outcome error]
                   (try
                     (observer
                      (cond-> {:operation (::observed-operation opts)
                               :provenance (if (pos? lookahead/*depth*)
                                             :lookahead
                                             :request)
                               :outcome outcome
                               :elapsed-nanos (- (execution/now-nanos) started)
                               :meters (request-counters/delta
                                        before
                                        (request-counters/snapshot ledger))}
                        error (assoc :error (or (:type (ex-data error))
                                                #?(:clj (class error)
                                                   :cljs (type error))))))
                     (catch #?(:clj Throwable :cljs :default) _ nil)))]
    (try
      (let [result (thunk)]
        (deliver! :completed nil)
        result)
      (catch #?(:clj Throwable :cljs :default) error
        (deliver! :failed error)
        (throw error)))))

(defn- scan-cache-context
  "The request's scan-response cache context. The memo is unconditional;
  the shared tier applies only to cache-enabled requests on an ordinary
  current basis, under a scope pinned by the scanned relation's generation
  from a proof this request already resolved (never acquired here)."
  [opts request-context]
  (let [state (request-context/active-state request-context)
        runtime (:runtime state)
        identity (:basis-identity state)
        tier (:scan-tier opts)
        ordinary? (and (not (::historical-basis? runtime))
                       (not= :speculative (:basis-kind identity))
                       (nil? (:speculative-id identity)))
        scope-fn
        (when (and tier
                   ordinary?
                   (:completed-cache-request? opts))
          (let [adapter (request-context/adapter request-context)
                base (delay
                       [(backend/backend-id adapter)
                        (:source-id identity)
                        (:branch identity)
                        (:source-lifecycle identity)
                        (backend/fingerprint adapter)
                        (backend/identity-contract adapter)
                        sealed-plan/fingerprint-domain])
                scopes (volatile! {})]
            (fn [relation-eid]
              (or (get @scopes relation-eid)
                  (let [resolved (when-not (:qualification state)
                                   (proof-frame/resolved-generation
                                    (force (:proof-frame-delay state)) relation-eid))]
                    ;; Compact rows contain data, never a qualification result.
                    ;; Exact basis scope remains safe when no managed qualifier
                    ;; proof is available, including raw qualifier mutations.
                    (let [scope (if resolved
                                  (conj @base (:schema-generation resolved)
                                        relation-eid (:generation resolved))
                                  (conj @base :exact identity relation-eid))]
                      (vswap! scopes assoc relation-eid scope)
                      scope))))))]
    {:memo (scan-cache/memo)
     :tier (when scope-fn tier)
     :scope-fn scope-fn
     ;; The engine applies the context only to scans against this adapter;
     ;; a cursor recovered on an older basis scans a different one.
     :adapter (request-context/adapter request-context)}))

(defn- with-selected-context
  [api source opts consistency-value f]
  (let [ledger (or (:request-counter-ledger opts)
                   request-counters/*ledger*
                   (request-counters/make-ledger))
        opts (assoc opts :request-counter-ledger ledger)]
    (request-counters/call-with-ledger
     ledger
     (fn []
       (request-counters/add! :public-entries)
       (request-counters/add! :contract-normalizations)
       (let [retained-basis (::retained-basis opts)
             context
             (if retained-basis
               (let [selected (:selected-snapshot retained-basis)
                     _ (when selected
                         (source/assert-open! selected))
                     adapter (:adapter retained-basis)
                     identity (:identity retained-basis)
                     runtime
                     (assoc opts
                            ::selection
                            (or (::retained-read-selection opts)
                                (:selection retained-basis))
                            ::historical-basis?
                            (:historical-basis? retained-basis)
                            ::completed-cache?
                            (:completed-cache-request? opts))]
                   ;; A per-read context borrows the retained basis. Ownership
                   ;; remains with the public Snapshot until eacl/release!.
                 (request-context/make-context
                  {:runtime runtime
                   :adapter adapter
                   :selected-snapshot nil
                   :basis-identity identity
                   :contract (:execution-contract opts)
                   :caveat-context (::caveat-context opts)
                   :qualification-options (qualification-options opts)
                   :derived-registry (:derived-schema-caches opts)
                   :counter-ledger ledger
                   :proof-diagnostic-fn
                   (when (:completed-cache-request? opts)
                     (fn [diagnostic]
                       (cache/record-proof-diagnostic!
                        (:basis-cache-store opts)
                        diagnostic)))}))
               (selected-context api source opts consistency-value))]
         (try
           (request-context/call-with-context
            context
            (fn [request-context]
              (binding [engine/*scan-cache*
                        (scan-cache-context opts request-context)]
                (if-let [observer (:io-observer opts)]
                  (observe-request observer opts ledger
                                   #(f request-context))
                  (f request-context)))))
           (finally
             (request-context/close! context))))))))

(defn- context-runtime
  [context]
  (request-context/runtime context))

(defn- context-selection
  [context]
  (::selection (context-runtime context)))

(defn- context-db
  [context]
  (:db (backend/state (request-context/adapter context))))

(defn- selected-cache-options
  [opts context]
  (let [context-state (request-context/active-state context)
        runtime (:runtime context-state)
        historical-basis? (::historical-basis? runtime)]
    (assoc runtime
           ::request-context-state context-state
           :qualification (:qualification context-state)
           ;; Nested operations (notably one scalar decision inside a batch)
           ;; refine the selected request's contract without selecting a new
           ;; basis. Preserve that operation-local semantic demand instead of
           ;; silently restoring the outer batch demand from context runtime.
           :execution-contract (:execution-contract opts)
           :completed-cache?
           (:completed-cache-request? opts)
           :historical-basis? historical-basis?
           :snapshot-semantic-identity
           (:basis-identity context-state)
           :request-lineage (:lineage context-state)
           :request-proof-frame-delay
           (:proof-frame-delay context-state)
           :request-schema-cache (:derived-delay context-state))))

(defn- request-proof-frame
  [opts]
  (or (:request-proof-frame opts)
      (some-> (:request-proof-frame-delay opts) force)))

(defn- rendered-page-request-within-limit?
  [query]
  (every?
   #(or (nil? %)
        (and (integer? %) (pos? %) (<= % 1000)))
   [(:first query) (:last query)]))

(defn- rendered-page-boundaries-plausible?
  [opts query]
  (every?
   (fn [field]
     (or (not (contains? query field))
         (cursor/plausible-token? opts (get query field))))
   [:after :before]))

(defn- rendered-page-request-eligible?
  [adapter opts operation query]
  (and (contains? #{:read-relationships
                    :lookup-resources
                    :lookup-subjects}
                  operation)
       (:basis-cache-store opts)
       (:completed-cache? opts)
       ;; A configured cursor TTL requires the current clock to decide whether
       ;; transport may be reused. Keep that uncommon policy on the ordinary
       ;; semantic-answer path; the default non-expiring transport can be
       ;; returned directly from this exact-basis tier.
       (nil? (:cursor-ttl-seconds opts))
       ;; A cursor minted by another policy may itself carry an expiry even
       ;; when this client mints non-expiring cursors. It remains on the
       ;; authenticated path for every request.
       (not (:transport-page-input-expiring? opts))
       (rendered-page-request-within-limit? query)
       ;; Never hash attacker-sized raw cursor input into a Caffeine key. The
       ;; ordinary decoder below owns the typed rejection for malformed input.
       (rendered-page-boundaries-plausible? opts query)
       (backend/deterministic? adapter)
       (= :selected-internal/immutable-external-injective-v3
          (backend/identity-contract adapter))))

(defn- canonical-public-object-identity
  "Returns a plain cache-key value for one canonical public SpiceObject.

  Rebuilding the three public fields avoids retaining a caller-owned record,
  metadata, or sorted-map comparator. Noncanonical IDs stay on the established
  internal-identity path, where a representation-sensitive custom codec cannot
  collide through Clojure equality."
  [object]
  (when (and (map? object)
             (keyword? (:type object))
             (some? (:id object))
             (nil? (:relation object))
             (cache/canonical-cursor-identity? (:id object)))
    {:type (:type object)
     :id (:id object)
     :relation (:relation object)}))

(defn- public-answer-key-eligible?
  [adapter]
  (and (backend/deterministic? adapter)
       (= :selected-internal/immutable-external-injective-v3
          (backend/identity-contract adapter))))

(defn- plain-cache-key-data
  "Copies portable query data without caller-owned collection implementations."
  [value]
  (cond
    (map? value)
    (persistent!
     (reduce-kv
      (fn [result key item]
        (assoc! result
                (plain-cache-key-data key)
                (plain-cache-key-data item)))
      (transient {})
      value))

    (vector? value)
    (mapv plain-cache-key-data value)

    (set? value)
    (persistent!
     (reduce
      (fn [result item]
        (conj! result (plain-cache-key-data item)))
      (transient #{})
      value))

    :else value))

(defn- plain-successful-query
  "Copies a successful-result identity into an ordinary persistent map."
  [query]
  (plain-cache-key-data (cache-identity/successful-result-query query)))

(defn- call-with-request-schema-cache
  "Runs selected-snapshot schema work against the request's proof-keyed
  derived generation.  This is schema decoding reuse, not authorization
  answer caching, and therefore remains active when `:cache? false` bypasses
  all result and subproblem caches."
  [opts f]
  (if-let [schema-cache (:request-schema-cache opts)]
    (binding [engine/*schema-cache* @schema-cache
              expression-persistence/*structural-cache*
              (:expression-metrics @schema-cache)
              expression-persistence/*expression-limits*
              (:expression-limits opts)
              engine/*proof-frame* (request-proof-frame opts)]
      (f))
    (f)))

(defn- permission-dependencies
  [adapter resource-type permission]
  (let [relation-ids
        (engine/permission-relationship-eids
         adapter resource-type permission)]
    {:relation-ids relation-ids
     :schema-scope
     {:permission-nodes
      (engine/permission-schema-nodes
       adapter resource-type permission)
      :relation-ids relation-ids}}))

(defn- detached-schema-state
  "Builds basis-bound lazy schema/proof state for an adapter that is not the
  request context's original adapter (notably exact cursor reconstruction)."
  [adapter opts basis-identity]
  (let [schema-generation
        (delay (backend/invoke adapter :schema-generation))
        request-proof-frame
        (proof-frame/request-frame
         adapter
         {:basis-identity basis-identity
          :schema-generation-fn #(force schema-generation)
          :diagnostic-fn
          (fn [diagnostic]
            (cache/record-proof-diagnostic!
             (:basis-cache-store opts)
             diagnostic))})]
    {:proof-frame request-proof-frame
     :schema-cache
     (delay
       (binding [engine/*proof-frame* request-proof-frame]
         (engine/schema-cache-for!
          (:derived-schema-caches opts)
          adapter basis-identity
          (force schema-generation))))}))

(defn- relationship-filter-relation-eids
  [adapter {:keys [resource-type relation subject-type]}]
  (when (and (keyword? resource-type) (keyword? relation))
    (->> (engine/relation-datoms adapter resource-type relation)
         (filter #(or (nil? subject-type)
                      (= subject-type (nth (:v %) 2))))
         (map :e)
         distinct
         sort
         vec)))

(defn- cursor-options
  "Request options for relay cursor handling.

  The request context's proof frame serves engine evaluation, answer reuse,
  checkpoint lookup, and cursor continuation, so one canonical dependency
  closure is read at most once from the selected adapter. Derived schema state
  and dependency discovery remain lazy until a cursor is minted or resumed."
  [request-context adapter opts selection resource-type permission
   relationship-dependency]
  (let [contract (:execution-contract opts)
        basis-identity
        (or (:snapshot-semantic-identity opts)
            (request-context/basis-identity request-context))
        candidate-proof-frame-delay
        (or (:request-proof-frame-delay opts)
            (some-> (:request-proof-frame opts) delay))
        candidate-schema-cache (:request-schema-cache opts)
        reuse-request-context?
        (identical? adapter (request-context/adapter request-context))
        detached-state-delay
        (when-not reuse-request-context?
          (delay (detached-schema-state adapter opts basis-identity)))
        request-proof-frame-delay
        (if reuse-request-context?
          (or candidate-proof-frame-delay
              (:proof-frame-delay
               (request-context/active-state request-context)))
          (delay (:proof-frame @detached-state-delay)))
        schema-cache
        (if reuse-request-context?
          (or candidate-schema-cache
              (:derived-delay
               (request-context/active-state request-context)))
          (delay (force (:schema-cache @detached-state-delay))))
        dependency-relation-ids
        (fn [candidate-adapter candidate-basis-identity]
          (let [same-basis?
                (and (identical? candidate-adapter adapter)
                     (= candidate-basis-identity basis-identity))
                candidate-state
                (when-not same-basis?
                  (detached-schema-state
                   candidate-adapter opts candidate-basis-identity))
                candidate-schema-cache
                (if same-basis?
                  schema-cache
                  (:schema-cache candidate-state))]
            (try
              (binding [engine/*schema-cache* @candidate-schema-cache
                        expression-persistence/*expression-limits*
                        (:expression-limits opts)]
                (let [permission-ids
                      (when (and resource-type permission)
                        (engine/permission-relationship-eids
                         candidate-adapter resource-type permission))
                      relationship-ids
                      (when relationship-dependency
                        (relationship-filter-relation-eids
                         candidate-adapter relationship-dependency))]
                  ;; A broad relationship scan cannot name a bounded relation
                  ;; dependency set through the current SPI. It therefore
                  ;; falls back to exact immutable basis identity.
                  (when (or (nil? relationship-dependency)
                            (some? relationship-ids))
                    (->> (concat permission-ids relationship-ids)
                         distinct
                         sort
                         vec))))
              (catch #?(:clj Exception :cljs :default) _
                nil))))]
    (assoc (dissoc opts :request-proof-frame)
           :snapshot-semantic-identity
           basis-identity
           :request-lineage
           (request-context/lineage-for-basis basis-identity)
           :request-proof-frame-delay request-proof-frame-delay
           :cursor-consistency-mode
           (get-in selection [:descriptor :mode])
           :cursor-request-token (:request-token selection)
           :cursor-freshness-floor
           (when (= :at-least-as-fresh
                    (get-in selection [:descriptor :mode]))
             (:request-token selection))
           :timeout-ms
           (if contract
             (min (:consistency-sync-timeout-ms opts)
                  (execution/remaining-millis contract))
             (:consistency-sync-timeout-ms opts))
           :request-schema-cache schema-cache
           :cursor-dependency-relation-ids-fn
           ;; Cursor reuse uses the same compiled dependency closure as the
           ;; request proof frame. If proof is unavailable, the cursor remains
           ;; bound to exact immutable snapshot identity. Datomic/Datahike may
           ;; select that exact snapshot on resume; current-only DataScript
           ;; fails closed after a relevant basis change.
           (when (and (:proof-equivalent-cursors? opts)
                      (or (and resource-type permission)
                          relationship-dependency))
             dependency-relation-ids))))

(defn- prune-retired-cursor-state! [opts]
  (retention/on-retirement!
   (:security-retirement-observed opts) (get-in opts [:format-options :keyring-snapshot])
   (fn [retired]
     (continuation/prune-retired! (:continuation-cache-store opts) retired)
     (range-reuse/prune-retired! (:range-tier opts) retired)
     (cache/prune-retired-rendered! (:basis-cache-store opts) retired))))

(defn- page-context
  [request-context opts operation query resource-type permission
   relationship-dependency]
  (let [opts (-> (selected-cache-options opts request-context)
                 (update :format-options secure/capture-keyring))
        _ (prune-retired-cursor-state! opts)
        ;; Low-level raw-DB entry points may receive a client's opts map. They
        ;; must remain bound to that caller-owned DB and must not reach through
        ;; the client's live source during cursor recovery.
        selection (context-selection request-context)
        opts (if (:selected-snapshot selection)
               opts
               (dissoc opts :source))
        adapter (request-context/adapter request-context)
        current-opts
        (cursor-options
         request-context adapter opts selection resource-type permission
         relationship-dependency)
        defer-boundary?
        (rendered-page-request-eligible?
         adapter current-opts operation query)
        prepared
        (relay/prepare-page-query
         adapter
         (cond-> current-opts
           defer-boundary?
           (assoc :defer-cursor-edge-internalization? true))
         operation query)
        page-adapter
        (:adapter prepared)
        page-selected-snapshot (:selected-snapshot prepared)
        continuation-context (:continuation-context prepared)]
    (try
      (let [page-semantic-identity
            (if page-selected-snapshot
              (source/semantic-identity page-selected-snapshot)
              (if (identical? page-adapter adapter)
                (request-context/basis-identity request-context)
                (throw
                 (ex-info
                  "Cursor recovery changed basis without transferring ownership."
                  {:type :eacl/backend-contract-violation
                   :eacl/error :eacl/backend-contract-violation
                   :operation :cursor-recovery}))))
            historical-basis?
            (= :as-of (:basis-kind page-semantic-identity))
            accepted-cursor-frame
            (when (and page-selected-snapshot
                       (proof-frame/descriptor?
                        (:frame continuation-context)))
              (:frame continuation-context))
            page-opts
            (assoc
             (cursor-options
              request-context page-adapter
              (assoc opts
                     :snapshot-semantic-identity page-semantic-identity)
              selection
              resource-type permission relationship-dependency)
             :snapshot-semantic-identity page-semantic-identity
             :cursor-dependency-context continuation-context
             :cursor-qualification-certificate (:qualification-certificate prepared)
             :cursor-security-kid (:security-kid prepared)
             :accepted-cursor-frame accepted-cursor-frame
             :transport-page-input-expiring?
             (:expiring-cursor-input? prepared)
             :historical-basis? historical-basis?
             :completed-cache?
             (:completed-cache-request? opts))]
        {:adapter page-adapter
         :request-context request-context
         :selected-snapshot page-selected-snapshot
         :snapshot-semantic-identity page-semantic-identity
         :db (:db (backend/state page-adapter))
         :opts page-opts
         :query (:query prepared)
         :deferred-cursor-edge-internalization?
         (:deferred-cursor-edge-internalization? prepared)})
      (catch #?(:clj Throwable :cljs :default) error
        (release-selected-after-error! page-selected-snapshot error)))))

(defn- with-page-context
  [request-context opts operation query resource-type permission
   relationship-dependency f]
  (let [page
        (page-context
         request-context opts operation query resource-type permission
         relationship-dependency)]
    (try
      (binding [engine/*qualification*
                (if (and engine/*qualification*
                         (not (identical? (:adapter page) (request-context/adapter request-context))))
                  (qualification/request-from-adapter
                   (:adapter page)
                   (assoc (qualification-options (:opts page))
                          :basis (:snapshot-semantic-identity page)))
                  engine/*qualification*)]
        (when (and engine/*qualification* (get-in page [:opts :cursor-qualification-certificate]))
          (qualification/observe-interval! engine/*qualification*
                                           (select-keys (get-in page [:opts :cursor-qualification-certificate]) [:start-ms :valid-until-ms :complete?])))
        (f (assoc-in page [:opts :qualification] engine/*qualification*)))
      (finally
        (when-let [selected (:selected-snapshot page)]
          (source/release! selected))))))

(defn- completed-answer-semantic-key
  [opts operation query]
  (let [contract (:execution-contract opts)]
    (cond-> {:operation operation
             :query query
             :evaluation (:evaluation contract)
             :demand (:demand contract)
     ;; Aggregate limits can affect returned page boundaries (for example
     ;; candidate-window exhaustion), not merely work cost.
             :aggregate-limits (:aggregate-limits contract)
             :engine-version engine/engine-version
             :order-abi engine/stable-order-abi
             :compiler-plan-compatibility engine/compiler-plan-compatibility
             :cache-value-abi completed-cache-value-abi
             :adapter-fingerprint (:adapter-fingerprint opts)
             :identity-contract (:identity-contract opts)
             :recursive-traversal-limits (:recursive-traversal-limits opts)
             :expression-limits (:expression-limits opts)
             :permission-tree-limits (:permission-tree-limits opts)}
      engine/*qualification*
      (assoc :qualification (qualification/exact-reuse-identity engine/*qualification*)))))

(defn- continuation-compute-fn
  "The engine call for a range-composition remainder or a segment-end
  resume: the request's internal query with its window replaced by
  `{:kind :size :boundary}` (an internal edge the segment retained) and,
  when the segment names its series, `:checkpoint-size`, evaluated by
  `compute-query` under the ordinary request bindings."
  [compute-query internal-query]
  (fn [{:keys [kind size boundary checkpoint-size]}]
    (compute-query
     (cond-> (-> internal-query
                 (dissoc :first :last :after :before :checkpoint-size)
                 (assoc kind size
                        (case kind :first :after :last :before) boundary))
       (pos-int? checkpoint-size) (assoc :checkpoint-size checkpoint-size)))))

(defn- cached-engine-result
  [request-context adapter opts operation query resource-type permission
   compute]
  (let [contract (:execution-contract opts)
        managed-reuse?
        (and (:managed-cache-enabled? opts)
             ;; Qualified managed proofs are a separate release obligation.
             ;; The current exact scope fixes source, basis, context, and time.
             (nil? engine/*qualification*)
             (not (:historical-basis? opts)))
        context-state (or (::request-context-state opts)
                          (request-context/active-state request-context))
        context-adapter (:adapter context-state)
        context-adapter? (identical? adapter context-adapter)
        candidate-proof-frame-delay
        (or (:request-proof-frame-delay opts)
            (some-> (:request-proof-frame opts) delay))
        candidate-schema-cache (:request-schema-cache opts)
        detached-state-delay
        (when-not context-adapter?
          (delay
            (detached-schema-state
             adapter opts (:snapshot-semantic-identity opts))))
        request-proof-frame-delay
        (if context-adapter?
          (:proof-frame-delay context-state)
          (delay
            (let [candidate (some-> candidate-proof-frame-delay force)]
              (if (and candidate
                       candidate-schema-cache
                       (identical? adapter (:adapter candidate)))
                candidate
                (:proof-frame @detached-state-delay)))))
        schema-cache
        (if context-adapter?
          (:derived-delay context-state)
          (delay
            (let [candidate (some-> candidate-proof-frame-delay force)]
              (if (and candidate
                       candidate-schema-cache
                       (identical? adapter (:adapter candidate)))
                (force candidate-schema-cache)
                (force (:schema-cache @detached-state-delay))))))
        request-relation-ids
        (delay
          (if-let [resolve-dependency-ids
                   (:cursor-dependency-relation-ids-fn opts)]
            (resolve-dependency-ids
             adapter (:snapshot-semantic-identity opts))
            (some-> (:cursor-dependency-relation-ids opts) force)))
        request-frame-descriptor
        (delay
          (or (:accepted-cursor-frame opts)
              (when-let [relation-ids @request-relation-ids]
                (proof-frame/descriptor
                 (proof-frame/resolve!
                  @request-proof-frame-delay relation-ids)))))
        evaluate-with
        (fn [thunk]
          (execution/check! contract :schema-plan)
          (let [value
                (binding [engine/*schema-cache* @schema-cache
                          expression-persistence/*structural-cache*
                          (:expression-metrics @schema-cache)
                          expression-persistence/*expression-limits*
                          (:expression-limits opts)
                          engine/*proof-frame* @request-proof-frame-delay
                          engine/*request-lineage*
                          (:request-lineage opts)
                          engine/*request-frame*
                          request-frame-descriptor
                          engine/*recursive-traversal-limits*
                          (:recursive-traversal-limits opts)
                          engine/*service-admission*
                          (:service-admission opts)
                          engine/*evaluation-mode*
                          (:evaluation contract)
                          execution/*contract* contract
                          subproblem/*decision-kernel*
                          (:decision-kernel opts)]
                  (thunk))]
            (execution/check! contract :semantic-evaluation)
            (cond
              (nil? engine/*qualification*) value
              (= :can? operation) (temporal/point-answer (:time engine/*qualification*) value)
              (contains? #{:lookup-resources :lookup-subjects :count-resources :count-subjects :read-relationships} operation)
              (assoc value :qualification-certificate
                     (if (and (= :read-relationships operation)
                              (nil? (get-in query [:public :authorization]))
                              (not= :expiry-active (get-in query [:public :relationship-state])))
                       (temporal/interval (:time engine/*qualification*) nil true)
                       (qualification/certificate engine/*qualification*)))
              :else value)))
        evaluate #(evaluate-with compute)
        cacheable?
        (and (:basis-cache-store opts)
             (:completed-cache? opts)
             (or (nil? contract)
                 (execution/cache-stage-available? contract)))]
    (if-not cacheable?
      (do
        (cache/record-current-bypass!
         (:basis-cache-store opts))
        {:value
         (binding [subproblem/*store* nil
                   subproblem/*exact-denotation-key-fn* nil
                   subproblem/*populate?* false]
           (evaluate))
         :cached? false
         :cache-tier nil
         :cache-basis nil})
      (let [_ (request-counters/add! :cache-key-builds)
            dependencies
            (delay
              (binding [engine/*schema-cache* @schema-cache
                        expression-persistence/*expression-limits*
                        (:expression-limits opts)
                        engine/*proof-frame* @request-proof-frame-delay]
                (let [permission-deps
                      (when (and resource-type permission)
                        (permission-dependencies
                         adapter resource-type permission))
                      page-deps
                      @request-relation-ids
                      relation-ids
                      (->> (concat (:relation-ids permission-deps)
                                   page-deps)
                           distinct
                           sort
                           vec)
                      speculative (:speculative-context opts)
                      relation-coordinate-fn
                      (:relation-coordinate-fn speculative)
                      selected-db (:db (backend/state adapter))
                      relationship-components
                      (when speculative
                        (when (fn? relation-coordinate-fn)
                          (into #{}
                                (keep #(relation-coordinate-fn selected-db %))
                                relation-ids)))
                      permission-components
                      (when speculative
                        (into #{}
                              (map (fn [[definition permission-name]]
                                     [:permission definition permission-name]))
                              (get-in permission-deps
                                      [:schema-scope :permission-nodes])))]
                  {:relation-ids relation-ids
                   :schema-scope
                   (assoc (or (:schema-scope permission-deps) {})
                          :relation-ids relation-ids)
                   :relationship-components relationship-components
                   :schema-components
                   (when speculative
                     (set/union relationship-components
                                permission-components))})))
            complete-proof
            (delay
              (proof-frame/resolve!
               @request-proof-frame-delay
               (:relation-ids @dependencies)))
            semantic-snapshot (:snapshot-semantic-identity opts)
            exact-basis-key (cache/exact-basis-key adapter semantic-snapshot)
            speculative (:speculative-context opts)
            speculative-effects (:effects speculative)
            speculative-disjoint?
            (delay
              (and speculative
                   (:complete? speculative-effects)
                   (set? (:relationship-components @dependencies))
                   (set? (:schema-components @dependencies))
                   (empty?
                    (set/intersection
                     (:relationship-components @dependencies)
                     (:relationships speculative-effects)))
                   (empty?
                    (set/intersection
                     (:schema-components @dependencies)
                     (:schema-components speculative-effects)))
                   (empty? (:other speculative-effects))))
            committed-proof-frame
            (delay
              (when @speculative-disjoint?
                (proof-frame/request-frame
                 adapter
                 {:basis-identity semantic-snapshot
                  :schema-generation-fn
                  (constantly (:root-schema-generation speculative))
                  :diagnostic-fn
                  (fn [diagnostic]
                    (cache/record-proof-diagnostic!
                     (:basis-cache-store opts) diagnostic))})))
            committed-proof
            (delay
              (when-let [frame @committed-proof-frame]
                (proof-frame/resolve!
                 frame (:relation-ids @dependencies))))
            semantic-key
            (cond-> (completed-answer-semantic-key opts operation query)
              (and engine/*qualification* (contains? #{:lookup-resources :lookup-subjects :count-resources :count-subjects :read-relationships} operation))
              (-> (assoc :qualification-certificate-format temporal/collection-format)
                  (update :qualification (fn [[format basis _ context evaluator]]
                                           [format basis context evaluator])))
              (= :expand-permission-tree operation)
              (dissoc :qualification)
              (and engine/*qualification* (= :can? operation))
              ;; Keep exact source/basis, context and evaluator while removing
              ;; time from this answer key. Its value now certifies time reuse.
              (-> (assoc :temporal-answer-format temporal/point-format)
                  (update :qualification (fn [[format basis _ context evaluator]]
                                           [format basis context evaluator]))))
            ;; Range reuse: on an exact and managed miss, any window of the
            ;; same walk is served from the retained segments; a window that
            ;; runs past a segment composes its tail with one continuation;
            ;; computed and composed pages extend the segments.
            range-tier
            (when (and (contains? #{:lookup-resources :lookup-subjects}
                                  operation)
                       (not speculative)
                       (not range-reuse/*disabled?*))
              (:range-tier opts))
            ;; Segments are scoped like managed answers: by the complete
            ;; proof descriptor over the walk's relation closure when
            ;; proof-managed reuse applies (so unrelated writes keep them
            ;; valid), else by the exact basis.
            range-scope
            (when range-tier
              (or (when (and managed-reuse? resource-type permission)
                    (try
                      (when-let [descriptor (proof-frame/descriptor @complete-proof)]
                        [:frame descriptor])
                      (catch #?(:clj Exception :cljs :default) _ nil)))
                  exact-basis-key))
            walk-key
            (when range-scope
              (range-reuse/walk-key
               [range-scope (or (:cursor-security-kid opts) (get-in opts [:format-options :current-kid]))]
               semantic-key))
            window
            (when walk-key
              (range-reuse/window semantic-key engine/max-page-size))
            continuation-compute (::continuation-compute opts)
            populate-range? (:populate-cache-request? opts true)
            derived? (volatile! false)
            composed? (volatile! false)
            evaluate
            (if-not (and walk-key window)
              evaluate
              (fn []
                (let [hit (range-reuse/lookup! range-tier walk-key window)
                      hit (if engine/*qualification*
                            (when (and (temporal/interval-valid? (:qualification-certificate hit))
                                       (temporal/reusable? (:qualification-certificate hit) (:time engine/*qualification*) true))
                              (qualification/observe-interval! engine/*qualification* (:qualification-certificate hit))
                              hit)
                            hit)
                      compute-and-publish
                      (fn []
                        (let [page (evaluate)]
                          (when populate-range?
                            (range-reuse/publish! range-tier walk-key window page))
                          page))]
                  (cond
                    (:page hit)
                    (do (vreset! derived? true)
                        (request-counters/add! :range-derivations)
                        (:page hit))

                    (and (:partial hit) continuation-compute)
                    (let [{:keys [partial continuation]} hit
                          remainder (evaluate-with
                                     #(continuation-compute continuation))
                          page (range-reuse/compose partial continuation remainder)]
                      (if page
                        (do (vreset! composed? true)
                            (request-counters/add! :range-compositions)
                            (when populate-range?
                              (range-reuse/publish! range-tier walk-key window page))
                            page)
                        (compute-and-publish)))

                    ;; The window starts at a segment's end: compute it as
                    ;; the continuation of the series that produced the
                    ;; segment, so its checkpoint at that boundary resumes.
                    (and (:continuation hit) continuation-compute)
                    (let [page (evaluate-with
                                #(continuation-compute (:continuation hit)))]
                      (when populate-range?
                        (range-reuse/publish! range-tier walk-key window page))
                      page)

                    :else (compute-and-publish)))))]
        (execution/check! contract :cache-lookup)
        (let [answer
              (if speculative
                (cache/resolve-managed-read-only!
                 (:basis-cache-store opts)
                 {:cache-lifecycle (:cache-lifecycle opts)
                  :snapshot-order (:revision semantic-snapshot)
                  :managed-source
                  (cache/managed-source-identity
                   (:request-lineage opts)
                   (:adapter-fingerprint opts)
                   (:identity-contract opts))
                  :managed-key-fn
                  (when (and @speculative-disjoint?
                             managed-reuse?
                             resource-type permission)
                    #(proof-frame/descriptor @committed-proof))}
                 semantic-key evaluate)
                (cache/resolve-basis!
                 (:basis-cache-store opts)
                 {:cache-lifecycle (:cache-lifecycle opts)
                  :exact-basis-key exact-basis-key
                  :evaluation-time-ms (:time engine/*qualification*)
                  :populate-cache?
                  (:populate-cache-request? opts true)
                  :populate-exact?
                  (::populate-exact-answer? opts true)
                  :managed-key-fn
                  (when (and managed-reuse?
                             resource-type permission)
                    #(proof-frame/descriptor @complete-proof))}
                 semantic-key evaluate))]
          (execution/check! contract :cache-publication)
          (when (and engine/*qualification* (get-in answer [:value :qualification-certificate]))
            (qualification/observe-interval! engine/*qualification* (get-in answer [:value :qualification-certificate])))
          (cond
            @derived? (assoc answer :cached? true :cache-tier :range)
            @composed? (assoc answer :cache-tier :range-composition)
            :else answer))))))

(defn- with-cache-info
  [value {:keys [cached? cache-basis]}]
  (if (map? value)
    (assoc (dissoc value :qualification-certificate) :cached? cached? :cache-basis cache-basis)
    value))

(def ^:private rendered-page-render-abi
  {:value-format cache/rendered-page-entry-format
   :cursor-codec cursor/cursor-version
   :cursor-continuation relay/cursor-continuation-semantic-abi})

(defn- rendered-page-semantic-key
  [opts operation normalized-public-query consistency-key]
  (cond-> (completed-answer-semantic-key
           opts operation
           {:public normalized-public-query
            :consistency consistency-key
            :cursor-policy
            (cursor/cache-policy-identity opts)
            :security-kid (get-in opts [:format-options :current-kid])
            :render-abi rendered-page-render-abi})
    engine/*qualification*
    (assoc :temporal-mode (relay/temporal-mode opts)
           :qualification-certificate-format temporal/collection-format)
    (and engine/*qualification* (= :live (relay/temporal-mode opts)))
    (update :qualification (fn [[format basis _ context evaluator]]
                             [format basis context evaluator]))))

(defn- rendered-page-cache-context
  [adapter opts operation public-query]
  ;; Exact database identity is insufficient for a projection that may change
  ;; outside that database. Eligibility requires both deterministic projection
  ;; and the explicit immutable-external identity contract; mutable codecs keep
  ;; using internal answers.
  (when (rendered-page-request-eligible?
         adapter opts operation public-query)
    (let [opts (update opts :format-options secure/capture-keyring)
          candidate-public-query
          (-> (cache-identity/successful-result-query public-query)
              relay/plain-page-query
              ;; The exact raw after/before token is intentionally retained.
              ;; Only a token previously authenticated and published for this
              ;; same query and exact basis can hit before cursor decoding.
              (dissoc :consistency))
          consistency-key
          ;; Selection already authenticated this descriptor. Retain the full
          ;; requested floor/exact token: two requests may select the same
          ;; current basis while imposing different cursor freshness bounds.
          ;; A mode-only key would let the lower-floor page bypass the stricter
          ;; request's ordinary cursor-consistency check.
          (consistency/descriptor (:consistency public-query))]
      (when (relay/cursor-query-data? candidate-public-query)
        (let [normalized-public-query
              (plain-cache-key-data candidate-public-query)]
          (when-let [exact-basis-key
                     (cache/exact-basis-key
                      adapter (:snapshot-semantic-identity opts))]
            (request-counters/add! :cache-key-builds)
            {:store (:basis-cache-store opts)
             :lookup-options
             {:cache-lifecycle (:cache-lifecycle opts)
              :evaluation-time-ms (:time engine/*qualification*)
              :exact-basis-key exact-basis-key}
             :publication-options
             {:cache-lifecycle (:cache-lifecycle opts)
              :exact-basis-key exact-basis-key
              :populate-cache? (:populate-cache-request? opts true)}
             :semantic-key
             (rendered-page-semantic-key
              opts operation normalized-public-query consistency-key)}))))))

(defn- lookup-rendered-page
  [opts cache-context]
  (when cache-context
    (execution/check! (:execution-contract opts) :cache-lookup)
    (cache/lookup-rendered-page!
     (:store cache-context)
     (:lookup-options cache-context)
     (:semantic-key cache-context))))

(defn- public-page-from-rendered
  [opts rendered provenance]
  (execution/check! (:execution-contract opts) :rendered-page-return)
  (when (and engine/*qualification* (:qualification-certificate rendered))
    (qualification/observe-interval! engine/*qualification* (:qualification-certificate rendered)))
  (with-cache-info (:page rendered) provenance))

(defn- selected-rendered-page-hit
  "Returns a complete transport page before any cursor decode when this exact
  raw request was already authenticated and published for the selected basis."
  [request-context opts operation query]
  (let [adapter (request-context/adapter request-context)
        selected-opts (selected-cache-options opts request-context)
        cache-context
        (rendered-page-cache-context
         adapter selected-opts operation query)]
    (when-let [hit (lookup-rendered-page selected-opts cache-context)]
      (public-page-from-rendered selected-opts (:value hit) hit))))

(defn- render-and-cache-page
  [adapter opts operation query cache-context answer]
  (let [public-page
        (if (= :read-relationships operation)
          (relay/externalize-relationship-page
           adapter opts operation query (:value answer))
          (relay/externalize-page
           adapter opts operation query (:value answer)))
        rendered
        (cond-> {:format cache/rendered-page-entry-format
                 :page public-page}
          (get-in opts [:format-options :current-kid])
          (assoc :security-kid (get-in opts [:format-options :current-kid]))
          engine/*qualification*
          (assoc :qualification-certificate
                 (let [current (:qualification-certificate (:value answer))
                       prior (:cursor-qualification-certificate opts)]
                   (if prior
                     (temporal/intersect-intervals current (select-keys prior [:start-ms :valid-until-ms :complete?]))
                     current))))]
    (when (and cache-context (not (:eacl.cache/imported? answer)))
      (cache/publish-rendered-page!
       (:store cache-context)
       (:publication-options cache-context)
       (:semantic-key cache-context)
       rendered))
    (public-page-from-rendered opts rendered answer)))

(defn- continuation-query-identity
  [query]
  (apply
   dissoc
   query
   [:first :last :after :before
    :consistency :cache? :populate-cache?
    :timeout-ms :cancellation-token]))

(defn- stale-cursor-anchor!
  [operation]
  (throw
   (ex-info
    "The cursor's query anchor no longer exists on the selected snapshot."
    {:type :eacl.pagination/stale-cursor
     :eacl/error :eacl.pagination/stale-cursor
     :operation operation
     :reason :query-anchor-identity-changed})))

(defn- cursor-request?
  [query]
  (or (some? (:after query))
      (some? (:before query))))

(defn- continuation-context
  [adapter opts operation query]
  (when-not (false? (:continuation-cache-request? opts))
    (continuation/private-context
     (:continuation-cache-store opts)
     adapter
     operation
     {:query (continuation-query-identity query)
      :evaluation (get-in opts [:execution-contract :evaluation])
      :recursive-traversal-limits
      (:recursive-traversal-limits opts)}
     {:request-proof-frame (request-proof-frame opts)
      :security-kid (or (:cursor-security-kid opts) (get-in opts [:format-options :current-kid]))
      :minting-security-kid (get-in opts [:format-options :current-kid])
      :request-lineage (:request-lineage opts)
      :populate-cache? (:populate-cache-request? opts true)})))

(defn- qualified-schema! [api db schema evaluator]
  (qualification-admission/schema!
   schema evaluator
   (when-let [capability (:qualified-publication-capability api)]
     (capability db))))

(defn- request-schema
  "The parsed public schema visible in `db`, for validating one request.

  Inside a cached computation the engine binds the client's proof-keyed
  schema generation (`engine/*schema-cache*`); its `:parsed-schema` slot is
  read once per generation, so validation costs no schema enumeration and
  cache hits never read the schema at all (validation runs on the miss
  path — no entry can exist for a request that failed validation, and every
  tier keys by an identity that fixes the schema generation). An unstamped
  database (no schema generation) or an unbound generation reads the schema
  directly."
  ([api db] (request-schema api db true))
  ([api db authorize?]
   (let [cache engine/*schema-cache*
         slot (:parsed-schema cache)
         catalog-slot (:validation-catalog cache)
         read-schema (if engine/*qualification*
                       (or (get-in api [:schema :read-authorization-schema])
                           (throw (ex-info "Qualified authorization requires structural schema reads."
                                           {:type :eacl/unsupported-capability
                                            :eacl/error :eacl/unsupported-capability
                                            :capability :qualified-authorization-schema})))
                       (get-in api [:schema :read-schema]))
         schema
         (if (and slot (or (some? (:schema-version cache)) (true? (:request-local? cache))))
           (let [schema (engine/memoized-derived! slot #(read-schema db))
                 names (if catalog-slot
                         (engine/memoized-derived! catalog-slot #(schema-errors/catalog schema))
                         (schema-errors/catalog schema))]
             (schema-errors/with-catalog schema names))
           (read-schema db))]
    ;; Parsed structure is shared; evaluator availability belongs to this client.
     (when (and authorize? engine/*qualification*)
       (qualified-schema! api db schema (:evaluator engine/*qualification*)))
     schema)))

(defn- authorization-scan-page
  [api opts request-context adapter selected-db cursor-opts filters
   internal-query validate!]
  (let [{:keys [subject permission on]} (:authorization filters)
        internal-subject ((:spice-object->internal opts) selected-db subject)
        schema-cache (:request-schema-cache cursor-opts)
        request-proof-frame (request-proof-frame cursor-opts)
        contract (:execution-contract opts)
        limits (:aggregate-limits contract)
        candidate-window (:candidate-window limits)
        ledger (request-context/counter-ledger request-context)
        ledger-before (request-counters/snapshot ledger)
        work-stats (atom {})
        work-before @work-stats
        counters
        (fn [output-units]
          (batch/aggregate-counters
           work-before @work-stats
           ledger-before (request-counters/snapshot ledger)
           output-units))
        ;; The validated context state, when the request carries it, lets each
        ;; candidate take the memo fast path instead of re-validating the
        ;; context's ownership and lifecycle.
        context-state (::request-context-state opts)
        memoized-decision!
        (fn [key build]
          (if context-state
            (request-context/memoized-active-state!
             context-state :decisions key build)
            (request-context/memoized! request-context :decisions key build)))
        accept?
        (fn [relationship]
          ;; The diagnostic aggregate is built only on the throw path.
          (execution/check! contract :authorization-candidate #(counters 0))
          (let [endpoint (get relationship on)
                allowed?
                (if-not (:id internal-subject)
                  false
                  (memoized-decision!
                   ;; Exactly the demand-key fields, built once per candidate.
                   [:authorization-scan
                    {:subject subject
                     :permission permission
                     :resource endpoint}]
                   #(binding [engine/*schema-cache* @schema-cache
                              expression-persistence/*expression-limits*
                              (:expression-limits opts)
                              engine/*proof-frame*
                              request-proof-frame
                              engine/*recursive-traversal-limits*
                              (:recursive-traversal-limits opts)
                              engine/*service-admission*
                              (:service-admission opts)
                              engine/*evaluation-mode* (:evaluation contract)
                              execution/*contract* contract
                              subproblem/*decision-kernel*
                              (:decision-kernel opts)]
                      (engine/can-eids?
                       adapter internal-subject permission endpoint))))]
            (batch/check-aggregate-limits! limits (counters 0) nil)
            allowed?))]
    ;; Root/schema validation is selected-snapshot work but precedes the first
    ;; physical relationship candidate.
    (binding [engine/*schema-cache* @schema-cache
              expression-persistence/*expression-limits*
              (:expression-limits opts)
              engine/*proof-frame* request-proof-frame]
      (validate!))
    (let [internal-page
          (binding [engine/*aggregate-work-stats* work-stats
                    relationship-filters/*validated-request?* true]
            ((get-in api [:impl :read-relationships])
             selected-db internal-query (:decision-kernel cursor-opts)
             (inspection/window-options engine/*qualification* filters
                                        {:candidate-window candidate-window :accept? accept?})))]
      (batch/check-aggregate-limits!
       limits (counters (count (:data internal-page))) nil)
      (inspection/decode-page engine/*qualification* internal-page))))

(defn read-relationships
  [api source {:as opts :keys [object-id->entid]} filters]
  ;; The unified filter contract validates the complete public query before
  ;; any snapshot selection or cursor work (backend-unification 9.1).
  (when-not relationship-filters/*validated-request?*
    (relationship-filters/validate! filters))
  (when-not authorization-filters/*validated-request?*
    (authorization-filters/validate-scan-authorization! filters))
  ;; A literal `*` subject filter selects wildcard relationships; a resource
  ;; can never be the wildcard, and a wildcard cannot be authorized.
  (when (= wildcard/object-id (:resource/id filters))
    (wildcard/wildcard-not-allowed!
     :read-relationships :resource
     {:type (:resource/type filters) :id (:resource/id filters)}))
  (wildcard/require-concrete! :read-relationships :subject
                              (:subject (:authorization filters)))
  (when (and (not *qualified-authorization-enabled?*) (contains? filters :relationship-state))
    (throw (ex-info "Qualified Relationship inspection is not enabled."
                    {:type :eacl/unsupported-capability :eacl/error :eacl/unsupported-capability
                     :capability :qualified-relationship-inspection})))
  (let [opts (ensure-execution-contract opts :read-relationships filters)
        authorization (:authorization filters)
        authorization-resource-type
        (when authorization
          (get filters (case (:on authorization)
                         :subject :subject/type
                         :resource :resource/type)))
        authorization-permission (:permission authorization)]
    (with-selected-context
      api source opts (:consistency filters)
      (fn [request-context]
        (inspection/page-info engine/*qualification* filters
                              (if-let [rendered-hit
                                       (selected-rendered-page-hit
                                        request-context opts :read-relationships filters)]
                                rendered-hit
                                (with-page-context
                                  request-context opts :read-relationships filters
                                  authorization-resource-type authorization-permission
                                  (when authorization
                                    {:resource-type (:resource/type filters)
                                     :relation (:resource/relation filters)
                                     :subject-type (:subject/type filters)})
                                  (fn [{request-context :request-context
                                        adapter :adapter page-db :db cursor-opts :opts
                                        page-query :query
                                        deferred-boundary?
                                        :deferred-cursor-edge-internalization?}]
                                    (let [rendered-cache
                                          (rendered-page-cache-context
                                           adapter cursor-opts :read-relationships filters)
                                          rendered-hit
                                          (lookup-rendered-page cursor-opts rendered-cache)]
                                      (if rendered-hit
                                        (public-page-from-rendered
                                         cursor-opts (:value rendered-hit) rendered-hit)
                                        (let [page-query
                                              (if deferred-boundary?
                                                (relay/internalize-prepared-page-query
                                                 adapter page-query)
                                                page-query)
                        ;; Schema validation runs on the miss path (inside the
                        ;; bound generation) and on unknown-object short-cuts.
                                              validate!
                                              (fn []
                                                (schema-errors/validate-authorized-relationship-read!
                                                 (request-schema api page-db (some? authorization))
                                                 filters)
                                                (when authorization
                                                  (engine/validate-caveat-context!
                                                   adapter authorization-resource-type authorization-permission)))
                                              subject-id (:subject/id filters)
                                              resource-id (:resource/id filters)
                                              subject-eid
                                              (when (public-id-present? subject-id)
                                                (object-id->entid page-db subject-id))
                                              resource-eid
                                              (when (public-id-present? resource-id)
                                                (object-id->entid page-db resource-id))
                                              internal-query
                                              (-> page-query
                                                  (dissoc :consistency :cache? :populate-cache?
                                                          :evaluation :timeout-ms
                                                          :cancellation-token :aggregate-limits
                                                          :authorization :relationship-state)
                                                  (cond->
                                                   (public-id-present? subject-id) (assoc :subject/id subject-eid)
                                                   (public-id-present? resource-id) (assoc :resource/id resource-eid)))]
                                          (if (or (and (public-id-present? subject-id) (nil? subject-eid))
                                                  (and (public-id-present? resource-id) (nil? resource-eid)))
                                            (do
                                              (call-with-request-schema-cache cursor-opts validate!)
                                              (if (cursor-request? filters)
                                                (stale-cursor-anchor! :read-relationships)
                                                (cond->
                                                 (assoc relay/empty-page
                                                        :cached? false :cache-basis nil)
                                                  (:authorization filters)
                                                  (assoc-in [:page-info :bounded?] false))))
                                            (let [answer-opts
                                                  (cond-> cursor-opts
                                                    rendered-cache
                                                    (assoc ::populate-exact-answer? false))
                                                  answer
                                                  (if authorization
                                                    (cached-engine-result
                                                     request-context adapter answer-opts
                                                     :read-relationships
                                                     (cache/lookup-page-query-identity
                                                      filters internal-query)
                                                     authorization-resource-type
                                                     authorization-permission
                                                     #(authorization-scan-page
                                                       api opts request-context adapter page-db
                                                       cursor-opts filters internal-query validate!))
                                                    (cached-engine-result
                                                     request-context adapter answer-opts
                                                     :read-relationships
                                                     (cache/lookup-page-query-identity
                                                      filters internal-query)
                                                     nil nil
                                                     #(do
                                                        (validate!)
                                                        (binding
                                                         [relationship-filters/*validated-request?*
                                                          true]
                                                          (if engine/*qualification*
                                                            (inspection/decode-page
                                                             engine/*qualification*
                                                             ((get-in api [:impl :read-relationships])
                                                              page-db internal-query (:decision-kernel cursor-opts)
                                                              (inspection/window-options
                                                               engine/*qualification* filters
                                                               (when (= :expiry-active (:relationship-state filters))
                                                                 {:candidate-window (get-in opts [:execution-contract :aggregate-limits :candidate-window])}))))
                                                            ((get-in api [:impl :read-relationships])
                                                             page-db internal-query (:decision-kernel cursor-opts)))))))]
                                              (render-and-cache-page
                                               adapter cursor-opts :read-relationships filters
                                               rendered-cache answer))))))))))))))

(defn spice-relationship->internal
  [db {:keys [spice-object->internal object-id->lookup-ref]}
   {:keys [subject relation resource] :as relationship}]
  (let [internalize
        (fn [object]
          (assoc (spice-object->internal db object)
                 :eacl.relationship/identity-guard
                 (if (wildcard/object? object)
                   wildcard/lookup-ref
                   (object-id->lookup-ref (:id object)))
                 ;; Resolution is intentionally performed against the selected
                 ;; basis, so an absent endpoint becomes nil in the internal
                 ;; object. Retain the bounded public identity solely for a
                 ;; precise, backend-independent typed error; it never enters
                 ;; transaction data or a cache key.
                 :eacl.relationship/public-object
                 (select-keys object [:type :id])))]
    (merge (select-keys relationship relationship-mutations/qualifier-keys)
           {:subject (internalize subject)
            :relation relation
            :resource (internalize resource)})))

(defn- response-token-for-revision
  [_api native-revision opts]
  (let [basis-source (:source opts)]
    (if (source/source? basis-source)
      (causal-token/issue
       (:zed-token-format-options opts)
       (merge
        {:backend (source/backend-id basis-source)
         :source-lifecycle
         (source/source-lifecycle basis-source)}
        (source/source-scope basis-source)
        native-revision))
      nil)))

(defn- response-token
  [api db opts]
  (response-token-for-revision
   api ((:db-native-revision api) db) opts))

(defn- write-response
  [api db opts]
  (if-let [token (response-token api db opts)]
    {:zed/token token}
    {}))

(defn- write-response-for-revision
  [api native-revision opts]
  (if-let [token
           (response-token-for-revision api native-revision opts)]
    {:zed/token token}
    {}))

(defn- committed-write-response
  "Acknowledges one committed backend revision only after any backend-specific
  monotonic durability hook has completed."
  [api db opts]
  (if-let [native-revision-fn (:db-native-revision api)]
    (let [native-revision (native-revision-fn db)]
      (when-let [after-commit! (:after-commit! api)]
        (after-commit! native-revision opts))
      (write-response-for-revision api native-revision opts))
    (write-response api db opts)))

(defn- relationship-commit-preconditions-first
  "Moves relationship transaction functions ahead of the mutations they
  validate while retaining the leading schema-fence CAS and the relative
  order of every mutation.

  DataScript and direct-writer Datahike use transaction functions to assert
  that every planned `:create` was absent at the transaction's linearization
  point. Running all of those assertions before any add/retract makes one
  batch observe the same calculation snapshot as the Datomic writer. Without
  this staging, `[:touch relationship]` followed by `[:create relationship]`
  made the create observe the touch inside the same transaction and fail only
  on the portable backends."
  [tx-data]
  (if-let [[schema-fence & operations] (seq tx-data)]
    (let [transaction-function? #(and (vector? %)
                                      (= :db.fn/call (first %)))]
      (into [schema-fence]
            (concat (filter transaction-function? operations)
                    (remove transaction-function? operations))))
    []))

(defn- validate-permission-root!
  [api request-context selected-db opts subject permission resource]
  (let [build
        #(do
           (schema-errors/validate-permission-request!
            (request-schema api selected-db)
            (or (:request-operation opts) :can?)
            {:resource-type (:type resource)
             :subject-type (:type subject)
             :permission permission})
           true)]
    (if-let [context-state (::request-context-state opts)]
      (request-context/memoized-active-state!
       context-state :prepared-roots
       [(:type resource) permission (:type subject)] build)
      (request-context/memoized!
       request-context :prepared-roots
       [(:type resource) permission (:type subject)] build))))

(defn- check-permission-in-context
  [api {:keys [spice-object->internal] :as opts} request-context
   subject permission resource]
  (let [operation (or (:request-operation opts) :can?)]
    (wildcard/require-concrete! operation :subject subject)
    (wildcard/require-concrete! operation :resource resource))
  (let [opts (selected-cache-options opts request-context)
        context-state (::request-context-state opts)
        adapter (:adapter context-state)
        selected-db (:db (backend/state adapter))
        validate!
        #(do (validate-permission-root!
              api request-context selected-db opts subject permission resource)
             (engine/validate-caveat-context! adapter (:type resource) permission))
        public-subject (canonical-public-object-identity subject)
        public-resource (canonical-public-object-identity resource)
        public-key?
        (and public-subject public-resource
             (public-answer-key-eligible? adapter))
        response
        (fn [answer]
          (cond-> {:allowed? (:value answer)
                   :cached? (:cached? answer)
                   :cache-basis (:cache-basis answer)
                   :evaluation (get-in opts [:execution-contract :evaluation])}
            engine/*qualification*
            (merge (authorization-result/check-result (evidence/decode (get-in answer [:value :value]))))))
        check-point (if engine/*qualification*
                      engine/check-evidence-eids
                      engine/can-eids?)]
    (if public-key?
      ;; Exact lookup precedes the compute closure, so a warm point decision
      ;; performs no Datomic/Dynamo identity lookup. Managed reuse is safe only
      ;; under the deterministic immutable/injective contract checked above.
      (response
       (cached-engine-result
        request-context adapter opts :can?
        {:public [public-subject permission public-resource]}
        (:type public-resource)
        permission
        #(let [internal-subject
               (spice-object->internal selected-db subject)
               internal-resource
               (spice-object->internal selected-db resource)]
           (validate!)
           (if (and (:id internal-subject) (:id internal-resource))
             (check-point
              adapter internal-subject permission internal-resource)
             false))))
      (let [internal-subject
            (spice-object->internal selected-db subject)
            internal-resource
            (spice-object->internal selected-db resource)]
        (if-not (and (:id internal-subject) (:id internal-resource))
          (do
            (call-with-request-schema-cache opts validate!)
            (cond-> {:allowed? false
                     :cached? false
                     :cache-basis nil
                     :evaluation (get-in opts [:execution-contract :evaluation])}
              engine/*qualification* (merge (authorization-result/check-result false))))
          (response
           (cached-engine-result
            request-context adapter opts :can?
            {:public [subject permission resource]
             :internal
             [internal-subject permission internal-resource]}
            (:type internal-resource)
            permission
            #(do
               (validate!)
               (check-point
                adapter internal-subject permission internal-resource)))))))))

(defn check-permission
  [api source opts subject permission resource consistency]
  (let [request
        (merge {:subject subject
                :permission permission
                :resource resource
                :consistency consistency}
               (:execution-request opts))
        opts (ensure-execution-contract
              opts (or (:request-operation opts) :can?) request)]
    (with-selected-context
      api source opts consistency
      #(check-permission-in-context
        api opts % subject permission resource))))

(defn- batch-counters
  [work-before work-stats ledger-before ledger output-units]
  (batch/aggregate-counters
   work-before @work-stats
   ledger-before (request-counters/snapshot ledger)
   output-units))

(defn- batch-demand-memo-key
  "Returns a request-local memo key only when public identity representation
  is canonical and the selected adapter certifies immutable/injective public
  identities. Noncanonical custom IDs are evaluated independently."
  [adapter {:keys [subject permission resource]}]
  (let [subject (canonical-public-object-identity subject)
        resource (canonical-public-object-identity resource)]
    (when (and subject resource (public-answer-key-eligible? adapter))
      (batch/demand-key
       {:subject subject :permission permission :resource resource}))))

(defn check-permissions
  [api source opts request]
  (let [request (batch/validate-request! request (:aggregate-limits opts))
        cache-controls (request-cache-controls request)
        checks (:checks request)]
    (if (empty? checks)
      (do
        ;; Validate every request-wide control without capturing cache state or
        ;; acquiring a snapshot.
        (caveat-context/prepare (get request :caveat-context {}))
        (execution/normalize opts :check-permissions request)
        [])
      (let [opts
            (-> opts
                (assoc :request-operation :check-permissions
                       :execution-request request
                       :completed-cache-request?
                       (:cache-enabled? cache-controls)
                       :populate-cache-request?
                       (:populate-cache? cache-controls))
                (ensure-execution-contract :check-permissions request))]
        (batch/call-with-demand-error
         0 batch/empty-aggregate-counters
         (fn []
           (with-selected-context
             api source opts (:consistency request)
             (fn [request-context]
               (let [batch-contract (:execution-contract opts)
                     scalar-contract (batch/scalar-contract batch-contract)
                     scalar-opts
                     (assoc opts :execution-contract scalar-contract)
                     ledger (request-context/counter-ledger request-context)
                     ledger-before (request-counters/snapshot ledger)
                     work-stats (atom {})
                     work-before @work-stats
                     adapter (request-context/adapter request-context)
                     counters-fn
                     #(batch-counters
                       work-before work-stats ledger-before ledger %)
                     limits (:aggregate-limits request)]
                 (binding [engine/*aggregate-work-stats* work-stats]
                   (loop [index 0
                          output (transient [])]
                     (if (= index (count checks))
                       (do
                         (try
                           ;; Lazy consumed-work: the aggregate delta is
                           ;; built only if the completion check throws.
                           (execution/check!
                            batch-contract :batch-complete
                            #(counters-fn index))
                           (catch #?(:clj Throwable :cljs :default) error
                             (batch/throw-demand-error!
                              error (dec index) (counters-fn index))))
                         (persistent! output))
                       (let [demand (nth checks index)
                             decision
                             (try
                               (execution/check!
                                batch-contract
                                :batch-demand-schedule
                                #(counters-fn index))
                               (let [{:keys [subject permission resource]}
                                     demand]
                                 (if-let [memo-key
                                          (batch-demand-memo-key adapter demand)]
                                   (request-context/memoized!
                                    request-context
                                    :decisions
                                    memo-key
                                    #(check-permission-in-context
                                      api scalar-opts request-context
                                      subject permission resource))
                                   (check-permission-in-context
                                    api scalar-opts request-context
                                    subject permission resource)))
                               (catch #?(:clj Throwable :cljs :default) error
                                 (batch/throw-demand-error!
                                  error index (counters-fn index))))
                             next-count (inc index)
                             counters (counters-fn next-count)]
                         (try
                           (batch/check-aggregate-limits!
                            limits counters index)
                           (catch #?(:clj Throwable :cljs :default) error
                             (batch/throw-demand-error!
                              error index counters)))
                         (recur next-count (conj! output decision)))))))))))))))

(defn- required-direct-relation-id
  [adapter resource-type relation subject-type]
  (or
   (some
    (fn [{:keys [e v]}]
      (when (= subject-type (nth v 2)) e))
    (engine/relation-datoms adapter resource-type relation))
   (throw
    (ex-info
     "Validated direct relationship definition is absent from the selected adapter."
     {:type :eacl/backend-integrity-error
      :eacl/error :eacl/backend-integrity-error
      :resource-type resource-type
      :relation relation
      :subject-type subject-type}))))

(defn- relationship-filtered-lookup-page
  [_api opts request-context adapter selected-db cursor-opts operation query
   internal-query validate!]
  (let [contract (:execution-contract opts)
        limits (:aggregate-limits contract)
        candidate-window (:candidate-window limits)
        schema-cache (:request-schema-cache cursor-opts)
        request-proof-frame (request-proof-frame cursor-opts)
        ledger (request-context/counter-ledger request-context)
        ledger-before (request-counters/snapshot ledger)
        work-stats (atom {})
        work-before @work-stats
        counters
        (fn [output-units]
          (batch/aggregate-counters
           work-before @work-stats
           ledger-before (request-counters/snapshot ledger)
           output-units))
        clause
        (case operation
          :lookup-resources (:resource/relationship query)
          :lookup-subjects (:subject/relationship query))
        public-anchor
        (case operation
          :lookup-resources (:subject clause)
          :lookup-subjects (:resource clause))
        internal-anchor ((:spice-object->internal opts)
                         selected-db public-anchor)]
    (binding [engine/*schema-cache* @schema-cache
              expression-persistence/*expression-limits*
              (:expression-limits opts)
              engine/*proof-frame* request-proof-frame]
      (validate!))
    (let [relation (:relation clause)
          result-type
          (case operation
            :lookup-resources (:resource/type query)
            :lookup-subjects (:subject/type query))
          relation-resource-type
          (case operation
            :lookup-resources result-type
            :lookup-subjects (:type public-anchor))
          relation-subject-type
          (case operation
            :lookup-resources (:type public-anchor)
            :lookup-subjects result-type)
          relation-id
          (binding [engine/*schema-cache* @schema-cache
                    expression-persistence/*expression-limits*
                    (:expression-limits opts)
                    engine/*proof-frame* request-proof-frame]
            (required-direct-relation-id
             adapter relation-resource-type relation relation-subject-type))
          direct-match! ((if engine/*qualification*
                           backend/direct-edge-invoker backend/direct-match-invoker) adapter)
          accept?
          (fn [candidate]
            (execution/check!
             contract :authorization-probe #(counters 0))
            (request-counters/add-probes!)
            (let [matches?
                  (if-not (:id internal-anchor)
                    false
                    (case operation
                      :lookup-resources
                      (direct-match!
                       (:type internal-anchor) (:id internal-anchor)
                       relation-id (:type candidate) (:id candidate))

                      :lookup-subjects
                      (direct-match!
                       (:type candidate) (:id candidate)
                       relation-id (:type internal-anchor)
                       (:id internal-anchor))))]
              (let [consumed (counters 0)]
                (execution/check!
                 contract :authorization-probe-complete consumed)
                (batch/check-aggregate-limits! limits consumed nil))
              (if engine/*qualification*
                (if matches? (qualification/qualify engine/*qualification* relation-id matches?) false)
                matches?)))
          engine-options
          {:continuation-cache-fn
           (fn []
             (continuation-context
              adapter cursor-opts operation query))
           :candidate-filter
           (assoc {:candidate-window candidate-window}
                  (if engine/*qualification* :accept-evidence :accept?) accept?)}
          internal-page
          (binding [engine/*schema-cache* @schema-cache
                    expression-persistence/*expression-limits*
                    (:expression-limits opts)
                    engine/*proof-frame* request-proof-frame
                    engine/*recursive-traversal-limits*
                    (:recursive-traversal-limits opts)
                    engine/*service-admission*
                    (when (zero? lookahead/*depth*)
                      (:service-admission opts))
                    engine/*evaluation-mode* (:evaluation contract)
                    engine/*aggregate-work-stats* work-stats
                    execution/*contract* contract
                    subproblem/*decision-kernel* (:decision-kernel opts)]
            ((case operation
               :lookup-resources engine/lookup-resources-eids
               :lookup-subjects engine/lookup-subjects-eids)
             adapter internal-query engine-options))
          _ (batch/check-aggregate-limits!
             limits (counters (count (:data internal-page))) nil)]
      internal-page)))

(defn- validate-lookup-request!
  "Validates a public lookup query, page keys included, before snapshot
  selection or cursor work. Page keys are checked on the caller's query, so a
  malformed page request reports the caller's opaque cursor strings. Once a
  cursor is authenticated its decoded edge is internal state and must never
  reach error data. Page normalization reads only whether each boundary is
  present, so the engine's later check of the decoded query agrees."
  [opts operation query]
  (authorization-filters/validate-lookup! operation query)
  (binding [subproblem/*decision-kernel*
            (or (:decision-kernel opts) subproblem/*decision-kernel*)]
    (engine/normalize-page-request query))
  query)

(defn lookup-resources
  [api source
   {:as opts :keys [spice-object->internal]}
   {:as query :keys [subject]}]
  (when-not authorization-filters/*validated-request?*
    (validate-lookup-request! opts :lookup-resources query))
  (wildcard/require-concrete! :lookup-resources :subject subject)
  (let [opts (ensure-execution-contract opts :lookup-resources query)]
    (with-selected-context
      api source opts (:consistency query)
      (fn [request-context]
        (if-let [rendered-hit
                 (selected-rendered-page-hit
                  request-context opts :lookup-resources query)]
          rendered-hit
          (with-page-context
            request-context opts :lookup-resources query
            (:resource/type query) (:permission query)
            (when-let [{:keys [relation subject]}
                       (:resource/relationship query)]
              {:resource-type (:resource/type query)
               :relation relation
               :subject-type (:type subject)})
            (fn [{request-context :request-context
                  adapter :adapter selected-db :db cursor-opts :opts
                  page-query :query
                  deferred-boundary?
                  :deferred-cursor-edge-internalization?}]
              (let [validate!
                    (fn []
                      (let [schema (request-schema api selected-db)]
                        (schema-errors/validate-permission-request!
                         schema
                         :lookup-resources
                         {:resource-type (:resource/type query)
                          :subject-type (:type subject)
                          :permission (:permission query)})
                        (schema-errors/validate-lookup-relationship!
                         schema :lookup-resources query)
                        (engine/validate-caveat-context!
                         adapter (:resource/type query) (:permission query)
                         (when-let [{:keys [relation subject]} (:resource/relationship query)]
                           {:resource-type (:resource/type query)
                            :relation relation
                            :subject-type (:type subject)}))))
                    rendered-cache
                    (rendered-page-cache-context
                     adapter cursor-opts :lookup-resources query)
                    rendered-hit
                    (lookup-rendered-page cursor-opts rendered-cache)]
                (if rendered-hit
                  (public-page-from-rendered
                   cursor-opts (:value rendered-hit) rendered-hit)
                  (let [page-query
                        (if deferred-boundary?
                          (relay/internalize-prepared-page-query
                           adapter page-query)
                          page-query)
                        internal-subject
                        (spice-object->internal selected-db subject)]
                    (if (nil? (:id internal-subject))
                      (do
                        (call-with-request-schema-cache cursor-opts validate!)
                        (if (cursor-request? query)
                          (stale-cursor-anchor! :lookup-resources)
                          (assoc relay/empty-page
                                 :cached? false :cache-basis nil)))
                      (let [internal-query
                            (-> page-query
                                (dissoc :consistency :cache? :populate-cache?
                                        :evaluation :timeout-ms
                                        :cancellation-token :aggregate-limits
                                        :resource/relationship)
                                (assoc :subject internal-subject))
                            answer-opts
                            (cond-> cursor-opts
                              rendered-cache
                              (assoc ::populate-exact-answer? false))
                            compute-query
                            (fn [internal-query]
                              (validate!)
                              (engine/lookup-resources-eids
                               adapter
                               internal-query
                               {:continuation-cache-fn
                                (fn []
                                  (continuation-context
                                   adapter cursor-opts
                                   :lookup-resources query))}))
                            compute
                            (if (:resource/relationship query)
                              #(relationship-filtered-lookup-page
                                api opts request-context adapter selected-db
                                cursor-opts :lookup-resources query
                                internal-query validate!)
                              #(compute-query internal-query))
                            answer-opts
                            (if (:resource/relationship query)
                              answer-opts
                              (assoc answer-opts ::continuation-compute
                                     (continuation-compute-fn
                                      compute-query internal-query)))
                            answer
                            (cached-engine-result
                             request-context adapter answer-opts
                             :lookup-resources
                             (cache/lookup-page-query-identity
                              query internal-query)
                             (:resource/type internal-query)
                             (:permission internal-query)
                             compute)]
                        (binding [subproblem/*decision-kernel*
                                  (:decision-kernel cursor-opts)]
                          (render-and-cache-page
                           adapter cursor-opts :lookup-resources query
                           rendered-cache answer))))))))))))))

(defn count-resources
  [api source
   {:as opts :keys [spice-object->internal]}
   {:as query :keys [subject]}]
  (wildcard/require-concrete! :count-resources :subject subject)
  (let [opts (ensure-execution-contract opts :count-resources query)]
    (with-selected-context
      api source opts (:consistency query)
      (fn [request-context]
        (let [selected-db (context-db request-context)
              adapter (request-context/adapter request-context)
              opts (selected-cache-options opts request-context)
              validate!
              (fn []
                (schema-errors/validate-permission-request!
                 (request-schema api selected-db)
                 :count-resources
                 {:resource-type (:resource/type query)
                  :subject-type (:type subject)
                  :permission (:permission query)})
                (engine/validate-caveat-context!
                 adapter (:resource/type query) (:permission query)))
              public-subject (canonical-public-object-identity subject)
              public-key?
              (and public-subject (public-answer-key-eligible? adapter))
              empty-answer
              #(authorization-result/count-result
                {:count 0 :truncated? false} (:count-limit query)
                (authorization-result/result-policy query))
              compute
              (fn [internal-subject]
                (validate!)
                (if (:id internal-subject)
                  (let [internal-query
                        (-> query
                            (assoc :subject internal-subject)
                            (dissoc :consistency :cache? :populate-cache?
                                    :evaluation :timeout-ms
                                    :cancellation-token))]
                    (engine/count-resources-eids adapter internal-query))
                  (empty-answer)))]
          (if public-key?
            (let [public-query
                  (-> (plain-successful-query query)
                      (dissoc :consistency)
                      (assoc :subject public-subject))
                  answer
                  (cached-engine-result
                   request-context adapter opts :count-resources
                   {:public public-query}
                   (:resource/type query)
                   (:permission query)
                   #(compute (spice-object->internal selected-db subject)))]
              (with-cache-info (:value answer) answer))
            (let [internal-subject
                  (spice-object->internal selected-db subject)]
              (if-not (:id internal-subject)
                (do
                  (call-with-request-schema-cache opts validate!)
                  (assoc (empty-answer) :cached? false :cache-basis nil))
                (let [internal-query
                      (-> query
                          (assoc :subject internal-subject)
                          (dissoc :consistency :cache? :populate-cache?
                                  :evaluation :timeout-ms
                                  :cancellation-token))
                      answer
                      (cached-engine-result
                       request-context adapter opts :count-resources
                       {:public (-> (plain-successful-query query)
                                    (dissoc :consistency))
                        :internal internal-query}
                       (:resource/type internal-query)
                       (:permission internal-query)
                       #(do
                          (validate!)
                          (engine/count-resources-eids adapter internal-query)))]
                  (with-cache-info (:value answer) answer))))))))))

(defn lookup-subjects
  [api source
   {:as opts :keys [spice-object->internal]}
   query]
  (when-not authorization-filters/*validated-request?*
    (validate-lookup-request! opts :lookup-subjects query))
  (wildcard/require-concrete! :lookup-subjects :resource (:resource query))
  (wildcard/require-concrete! :lookup-subjects :resource
                              (:resource (:subject/relationship query)))
  (let [opts (ensure-execution-contract opts :lookup-subjects query)]
    (with-selected-context
      api source opts (:consistency query)
      (fn [request-context]
        (if-let [rendered-hit
                 (selected-rendered-page-hit
                  request-context opts :lookup-subjects query)]
          rendered-hit
          (with-page-context
            request-context opts :lookup-subjects query
            (:type (:resource query)) (:permission query)
            (when-let [{:keys [relation resource]}
                       (:subject/relationship query)]
              {:resource-type (:type resource)
               :relation relation
               :subject-type (:subject/type query)})
            (fn [{request-context :request-context
                  adapter :adapter selected-db :db cursor-opts :opts
                  page-query :query
                  deferred-boundary?
                  :deferred-cursor-edge-internalization?}]
              (let [validate!
                    (fn []
                      (let [schema (request-schema api selected-db)]
                        (schema-errors/validate-permission-request!
                         schema
                         :lookup-subjects
                         {:resource-type (:type (:resource query))
                          :subject-type (:subject/type query)
                          :permission (:permission query)})
                        (schema-errors/validate-lookup-relationship!
                         schema :lookup-subjects query)
                        (engine/validate-caveat-context!
                         adapter (:type (:resource query)) (:permission query)
                         (when-let [{:keys [relation resource]} (:subject/relationship query)]
                           {:resource-type (:type resource)
                            :relation relation
                            :subject-type (:subject/type query)}))))
                    rendered-cache
                    (rendered-page-cache-context
                     adapter cursor-opts :lookup-subjects query)
                    rendered-hit
                    (lookup-rendered-page cursor-opts rendered-cache)]
                (if rendered-hit
                  (public-page-from-rendered
                   cursor-opts (:value rendered-hit) rendered-hit)
                  (let [page-query
                        (if deferred-boundary?
                          (relay/internalize-prepared-page-query
                           adapter page-query)
                          page-query)
                        internal-resource
                        (spice-object->internal selected-db (:resource query))]
                    (if-not (:id internal-resource)
                      (do
                        (call-with-request-schema-cache cursor-opts validate!)
                        (if (cursor-request? query)
                          (stale-cursor-anchor! :lookup-subjects)
                          (assoc relay/empty-page
                                 :cached? false :cache-basis nil)))
                      (let [internal-query
                            (-> page-query
                                (dissoc :consistency :cache? :populate-cache?
                                        :evaluation :timeout-ms
                                        :cancellation-token :aggregate-limits
                                        :subject/relationship)
                                (assoc :resource internal-resource))
                            answer-opts
                            (cond-> cursor-opts
                              rendered-cache
                              (assoc ::populate-exact-answer? false))
                            compute-query
                            (fn [internal-query]
                              (validate!)
                              (engine/lookup-subjects-eids
                               adapter
                               internal-query
                               {:continuation-cache-fn
                                (fn []
                                  (continuation-context
                                   adapter cursor-opts
                                   :lookup-subjects query))}))
                            compute
                            (if (:subject/relationship query)
                              #(relationship-filtered-lookup-page
                                api opts request-context adapter selected-db
                                cursor-opts :lookup-subjects query
                                internal-query validate!)
                              #(compute-query internal-query))
                            answer-opts
                            (if (:subject/relationship query)
                              answer-opts
                              (assoc answer-opts ::continuation-compute
                                     (continuation-compute-fn
                                      compute-query internal-query)))
                            answer
                            (cached-engine-result
                             request-context adapter answer-opts
                             :lookup-subjects
                             (cache/lookup-page-query-identity
                              query internal-query)
                             (:type (:resource internal-query))
                             (:permission internal-query)
                             compute)]
                        (binding [subproblem/*decision-kernel*
                                  (:decision-kernel cursor-opts)]
                          (render-and-cache-page
                           adapter cursor-opts :lookup-subjects query
                           rendered-cache answer))))))))))))))

(defn count-subjects
  [api source
   {:as opts :keys [spice-object->internal]}
   query]
  (wildcard/require-concrete! :count-subjects :resource (:resource query))
  (let [opts (ensure-execution-contract opts :count-subjects query)]
    (with-selected-context
      api source opts (:consistency query)
      (fn [request-context]
        (let [selected-db (context-db request-context)
              adapter (request-context/adapter request-context)
              opts (selected-cache-options opts request-context)
              validate!
              (fn []
                (schema-errors/validate-permission-request!
                 (request-schema api selected-db)
                 :count-subjects
                 {:resource-type (:type (:resource query))
                  :subject-type (:subject/type query)
                  :permission (:permission query)})
                (engine/validate-caveat-context!
                 adapter (:type (:resource query)) (:permission query)))
              resource (:resource query)
              public-resource (canonical-public-object-identity resource)
              public-key?
              (and public-resource (public-answer-key-eligible? adapter))
              empty-answer
              #(authorization-result/count-result
                {:count 0 :truncated? false} (:count-limit query)
                (authorization-result/result-policy query))
              compute
              (fn [internal-resource]
                (validate!)
                (if (:id internal-resource)
                  (let [internal-query
                        (-> query
                            (assoc :resource internal-resource)
                            (dissoc :consistency :cache? :populate-cache?
                                    :evaluation :timeout-ms
                                    :cancellation-token))]
                    (engine/count-subjects-eids adapter internal-query))
                  (empty-answer)))]
          (if public-key?
            (let [public-query
                  (-> (plain-successful-query query)
                      (dissoc :consistency)
                      (assoc :resource public-resource))
                  answer
                  (cached-engine-result
                   request-context adapter opts :count-subjects
                   {:public public-query}
                   (:type public-resource)
                   (:permission query)
                   #(compute (spice-object->internal selected-db resource)))]
              (with-cache-info (:value answer) answer))
            (let [internal-resource
                  (spice-object->internal selected-db resource)]
              (if-not (:id internal-resource)
                (do
                  (call-with-request-schema-cache opts validate!)
                  (assoc (empty-answer) :cached? false :cache-basis nil))
                (let [internal-query
                      (-> query
                          (assoc :resource internal-resource)
                          (dissoc :consistency :cache? :populate-cache?
                                  :evaluation :timeout-ms
                                  :cancellation-token))
                      answer
                      (cached-engine-result
                       request-context adapter opts :count-subjects
                       {:public (-> (plain-successful-query query)
                                    (dissoc :consistency))
                        :internal internal-query}
                       (:type (:resource internal-query))
                       (:permission internal-query)
                       #(do
                          (validate!)
                          (engine/count-subjects-eids adapter internal-query)))]
                  (with-cache-info (:value answer) answer))))))))))

(defn expand-permission-tree
  [api source opts query]
  (permission-tree/validate-request! query)
  (wildcard/require-concrete! :expand-permission-tree :resource (:resource query))
  (let [opts (ensure-execution-contract
              opts :expand-permission-tree query)
        contract (:execution-contract opts)]
    (with-selected-context
      api source opts (:consistency query)
      (fn [request-context]
        (let [adapter (request-context/adapter request-context)
              db (context-db request-context)
              opts (selected-cache-options opts request-context)
              public-resource
              (canonical-public-object-identity (:resource query))
              public-key?
              (and public-resource (public-answer-key-eligible? adapter))
              answer-opts
              (cond-> opts
                (not public-key?) (assoc :completed-cache? false))
              semantic-query
              (when public-key?
                (-> (plain-successful-query query)
                    (dissoc :consistency)
                    (assoc :resource public-resource)))
              validate!
              (fn []
                (schema-errors/validate-expansion-request!
                 (request-schema api db)
                 :expand-permission-tree
                 (:type (:resource query))
                 (:permission query)))
              answer
              (cached-engine-result
               request-context adapter answer-opts :expand-permission-tree
               (or semantic-query
                   (dissoc query :consistency :cache? :populate-cache?
                           :timeout-ms :cancellation-token))
               (:type (:resource query))
               (:permission query)
               #(do
                  (validate!)
                  (permission-tree/expand
                   adapter
                   {:limits (:permission-tree-limits opts)
                    :execution-contract contract
                    ;; Decodes stored qualifiers for display only. The tree
                    ;; never reads the request's time or Caveat context, so
                    ;; its answer key correctly omits the qualification.
                    :qualification (:qualification opts)}
                   (:resource query)
                   (:permission query))))
              tree (:value answer)]
          (execution/check! contract :permission-tree-token-issuance)
          (let [token
                (permission-tree/selected-basis-token opts)]
            (execution/check! contract :permission-tree-token-issued)
            {:expanded-at token
             :tree-root tree}))))))

(defn- request-cache-controls
  [request]
  (let [cache-option
        (cache/validate-request-cache-option! (:cache? request))
        populate-option
        (cache/validate-request-populate-option!
         (:populate-cache? request))]
    {:cache-enabled? (not (false? cache-option))
     :populate-cache? (not (false? populate-option))}))

#?(:clj (ns-unmap *ns* 'Runtime))
(defrecord Runtime [])
(defrecord RuntimeCacheLifecycle
           [token source-incarnation source-lifecycle basis-cache-store
            continuation-cache-store cursor-codec-cache
            cursor-construction-cache derived-schema-caches scan-tier
            range-tier qualifier-decode-cache content-revision security-retirement-observed])
(defrecord Basis [adapter selected-snapshot identity selection basis-kind
                  historical-basis? execution-constraints release-state
                  owner-thread acquired-at-ms maximum-retention-ms
                  source-incarnation speculative evaluation-time-ms
                  token-memo])

(def ^:private runtime-lifecycle-option-keys
  #{:source-lifecycle :basis-cache-store :continuation-cache-store
    :cursor-codec-cache :cursor-construction-cache :derived-schema-caches
    :scan-tier :range-tier :qualifier-decode-cache :security-retirement-observed})

;; A transient Acl read has already captured and attached one immutable
;; lifecycle options map before selecting its basis. Keep that map opaque
;; while delegating through Snapshot so the delegated read does not expand
;; and rebuild the large runtime map a second time.
(def ^:private prepared-runtime-options-key
  ::prepared-runtime-options)

(defn- runtime-lifecycle-options
  [lifecycle]
  (select-keys lifecycle runtime-lifecycle-option-keys))

(defn- cache-entry-capacity
  [cache-option]
  (if (and (map? cache-option)
           (integer? (:max-entries cache-option)))
    (:max-entries cache-option)
    1024))

(defn- runtime-content-change-fn
  [runtime-lifecycle-state lifecycle-token]
  (fn []
    (loop []
      (let [current @runtime-lifecycle-state]
        (when (identical? lifecycle-token (:token current))
          (let [next (update current :content-revision inc)]
            (when-not (compare-and-set! runtime-lifecycle-state current next)
              (recur))))))))

(defn- fresh-authorization-children
  [{:keys [cache-option proof-contract-reporter runtime-lifecycle-state]}
   lifecycle-token]
  (let [basis-cache-store
        (cache/basis-cache-for-option
         cache-option
         {:proof-contract-reporter proof-contract-reporter
          :content-change-fn
          (runtime-content-change-fn
           runtime-lifecycle-state lifecycle-token)})]
    {:basis-cache-store basis-cache-store
     :continuation-cache-store
     (when basis-cache-store
       (continuation/make-store
        {:max-entries (cache-entry-capacity cache-option)
         :telemetry? (:telemetry-enabled? basis-cache-store)}))}))

(defn- scan-tier-for-config
  "The client's shared scan-response tier: present only while the client
  cache is enabled and `:scan-cache` is not `false`."
  [{:keys [scan-cache-option]} basis-cache-store]
  (when (and basis-cache-store (not (false? scan-cache-option)))
    (scan-cache/tier (if (map? scan-cache-option) scan-cache-option {}))))

(defn- range-tier-for
  "The client's range-reuse tier: present only while the client cache is
  enabled and `:range-reuse` is not `false`."
  [{:keys [range-reuse-option]} basis-cache-store]
  (when (and basis-cache-store (not (false? range-reuse-option)))
    (range-reuse/tier (if (map? range-reuse-option) range-reuse-option {}))))

(defn- qualifier-tier-for
  [{:keys [qualifier-cache-option]} basis-cache-store]
  (when basis-cache-store (qualifier-cache/cache qualifier-cache-option)))

(defn- fresh-runtime-cache-lifecycle
  [{:keys [cache-option derived-schema-store-factory]
    :as config}
   source-lifecycle content-revision]
  (let [token (atom nil)
        {:keys [basis-cache-store continuation-cache-store]}
        (fresh-authorization-children config token)
        capacity (cache-entry-capacity cache-option)
        cursor-codec-cache
        (when basis-cache-store
          (cursor/codec-cache {:max-entries capacity}))
        cursor-construction-cache
        (or cursor-codec-cache
            (cursor/codec-cache {:max-entries capacity}))]
    (->RuntimeCacheLifecycle
     token
     (atom nil)
     source-lifecycle
     basis-cache-store
     continuation-cache-store
     cursor-codec-cache
     cursor-construction-cache
     (derived-schema-store-factory)
     (scan-tier-for-config config basis-cache-store)
     (range-tier-for config basis-cache-store)
     (qualifier-tier-for config basis-cache-store)
     content-revision
     (atom nil))))

(defn- narrow-runtime-cache-lifecycle
  [config current content-revision]
  (let [token (atom nil)
        {:keys [basis-cache-store continuation-cache-store]}
        (fresh-authorization-children config token)
        previous-basis-store (:basis-cache-store current)
        basis-cache-store
        (if (and basis-cache-store previous-basis-store)
          ;; A proof contract violation is sticky for the source lifecycle,
          ;; not merely for one answer-store generation. Share the atoms rather
          ;; than copying their values so an old in-flight request that reports
          ;; after this rotation still disables the installed store.
          (assoc basis-cache-store
                 :managed-lifting-disabled?
                 (:managed-lifting-disabled? previous-basis-store)
                 :reported-contract-violations
                 (:reported-contract-violations previous-basis-store))
          basis-cache-store)]
    (->RuntimeCacheLifecycle
     token
     (:source-incarnation current)
     (:source-lifecycle current)
     basis-cache-store
     continuation-cache-store
     (:cursor-codec-cache current)
     (:cursor-construction-cache current)
     (:derived-schema-caches current)
     (scan-tier-for-config config basis-cache-store)
     (range-tier-for config basis-cache-store)
     (qualifier-tier-for config basis-cache-store)
     content-revision
     (atom nil))))

(defn- lifecycle-content-revision
  [lifecycle]
  (:content-revision lifecycle))

(def ^:private cumulative-cache-counter-keys
  #{:hits :misses :puts :exact-hits :managed-hits :bypasses
    :expirations :restores :stamp-failures :retention-ineligible-pages
    :proof-unavailable :proof-contract-violations
    :rendered-page-hits :rendered-page-misses :rendered-page-puts
    :rendered-page-publication-races :rendered-page-rejections
    :rendered-page-store-errors})

(def ^:private cumulative-cache-map-counter-keys
  #{:proof-unavailable-reasons :proof-contract-violation-reasons})

(defn- merge-cache-counters
  [current previous]
  (let [with-scalars
        (reduce
         (fn [result key]
           (update result key (fnil + 0) (get previous key 0)))
         current
         cumulative-cache-counter-keys)]
    (reduce
     (fn [result key]
       (update result key
               #(merge-with + (or % {}) (get previous key {}))))
     with-scalars
     cumulative-cache-map-counter-keys)))

(defn- accumulate-detached-cache-counters!
  [runtime lifecycle]
  (when-let [store (:basis-cache-store lifecycle)]
    (when (:telemetry-enabled? store)
      (swap! (::runtime-cache-lifecycle-metrics runtime)
             #(merge-cache-counters % (cache/basis-cache-stats store)))))
  nil)

(defn- record-runtime-cache-expiration!
  [runtime lifecycle]
  (when (some-> (:basis-cache-store lifecycle)
                :telemetry-enabled?)
    (swap! (::runtime-cache-lifecycle-metrics runtime)
           update :expirations (fnil inc 0)))
  nil)

(defn- attach-runtime-cache-lifecycle
  [options lifecycle]
  (-> (apply dissoc options runtime-lifecycle-option-keys)
      (merge (runtime-lifecycle-options lifecycle))
      (assoc :runtime-cache-lifecycle lifecycle
             :cache-lifecycle
             (cache/capture-cache-lifecycle
              (:basis-cache-store lifecycle)))))

(def ^:private runtime-option-keys
  #{:adapter-fingerprint :adapter-deterministic? :aggregate-limits
    ::evaluation-clock :caveat-evaluator :qualifier-decode-cache
    :continuation-cache-store :basis-cache-store
    :cursor-codec-cache :cursor-construction-cache :decision-kernel
    :derived-schema-caches :expression-limits
    :entid->object-id :object-id->entid
    :object-id->lookup-ref :object->entid :internal-object->spice
    :spice-object->internal :internal-cursor->spice
    :spice-cursor->internal :format-options :zed-token-format-options :cursor-ttl-seconds
    :token-ttl-seconds :managed-cache-enabled?
    :proof-equivalent-cursors? :identity-contract
    :proof-contract-reporter
    :recursive-traversal-limits :permission-tree-limits
    :execution-timeout-ms :consistency-sync-timeout-ms
    :service-admission :source-lifecycle :runtime-lifecycle-state
    :maximum-snapshot-retention-ms :io-observer :lookahead-state})

(defn- reader-api
  [api]
  {:backend-id (:backend-id api)
   :entid (:entid api)
   :qualified-plan (:qualified-plan api)
   :qualified-publication-capability (:qualified-publication-capability api)
   :basis-adapter (:basis-adapter api)
   :basis-adapter-config-keys (:basis-adapter-config-keys api)
   :native-with (:native-with api)
   :normalize-report-datom (:normalize-report-datom api)
   :transaction-datom? (:transaction-datom? api)
   :schema-storage-datom? (:schema-storage-datom? api)
   :relation-version-attribute (:relation-version-attribute api)
   :prepare-relationship-tx (:prepare-relationship-tx api)
   :schema {:read-schema (get-in api [:schema :read-schema])
            :read-authorization-schema (get-in api [:schema :read-authorization-schema])
            :generation (get-in api [:schema :generation])
            :plan-replacement (get-in api [:schema :plan-replacement])}
   :impl {:validate-relationship-operation!
          (get-in api [:impl :validate-relationship-operation!])
          :relationship-publication-input
          (get-in api [:impl :relationship-publication-input])
          :relationship-relation-id
          (get-in api [:impl :relationship-relation-id])
          :relation-coordinate (get-in api [:impl :relation-coordinate])
          :tx-update-relationship
          (get-in api [:impl :tx-update-relationship])
          :affected-relation-ids
          (get-in api [:impl :affected-relation-ids])
          :read-relationships (get-in api [:impl :read-relationships])}})

(defn- runtime-options
  [runtime]
  (or (get runtime prepared-runtime-options-key)
      (let [options (into {} runtime)
            lifecycle
            (or (::captured-runtime-cache-lifecycle options)
                (some-> (:runtime-lifecycle-state options) deref))]
        (if lifecycle
          (attach-runtime-cache-lifecycle options lifecycle)
          options))))

(defn- typed-capability-error!
  [capability target]
  (throw
   (ex-info
    "Authorization target does not support this capability."
    {:type :eacl/unsupported-capability
     :eacl/error :eacl/unsupported-capability
     :capability capability
     :target target})))

(defn- monotonic-millis
  []
  #?(:clj (quot (System/nanoTime) 1000000)
     :cljs (.now js/Date)))

(declare release-basis!)

(defn- enforce-basis-retention!
  [basis]
  (when-let [maximum (:maximum-retention-ms basis)]
    (let [age (- (monotonic-millis) (:acquired-at-ms basis))]
      (when (>= age maximum)
        ;; This runs only after the ordinary open/thread checks below.  An
        ;; owned native value is therefore released on its acquiring thread;
        ;; a direct borrowed value only closes the EACL wrapper.
        (release-basis! basis)
        (throw
         (ex-info
          "Authorization snapshot exceeded its configured retention bound."
          {:type :eacl/snapshot-retention-exceeded
           :eacl/error :eacl/snapshot-retention-exceeded
           :backend (get-in basis [:identity :backend])
           :maximum-retention-ms maximum
           :age-ms age}))))))

(defn- basis-open!
  [basis]
  (if-let [selected (:selected-snapshot basis)]
    (do
      (source/assert-open! selected)
      (enforce-basis-retention! basis))
    (do
      #?(:clj
         (when (and (= :acquiring-thread
                       (get-in basis
                               [:execution-constraints :snapshot-thread]))
                    (not (identical? (:owner-thread basis)
                                     (Thread/currentThread))))
           (throw
            (ex-info
             "Authorization snapshot escaped its acquiring thread."
             {:type :eacl/snapshot-thread-violation
              :eacl/error :eacl/snapshot-thread-violation
              :backend (get-in basis [:identity :backend])
              :phase :snapshot-access
              :constraint :acquiring-thread}))))
      (when (= :released @(:release-state basis))
        (throw
         (ex-info
          "Authorization snapshot has already been released."
          {:type :eacl/snapshot-released
           :eacl/error :eacl/snapshot-released
           :backend (get-in basis [:identity :backend])})))
      (enforce-basis-retention! basis)))
  basis)

(defn- basis-released?
  [basis]
  (if-let [selected (:selected-snapshot basis)]
    (source/released? selected)
    (= :released @(:release-state basis))))

(defn- release-basis!
  [basis]
  (if-let [selected (:selected-snapshot basis)]
    (let [released? (source/release! selected)]
      (when released?
        (request-counters/add! :releases))
      released?)
    (do
      #?(:clj
         (when (and (= :acquiring-thread
                       (get-in basis
                               [:execution-constraints :release-thread]))
                    (not (identical? (:owner-thread basis)
                                     (Thread/currentThread))))
           (throw
            (ex-info
             "Authorization snapshot release escaped its acquiring thread."
             {:type :eacl/snapshot-thread-violation
              :eacl/error :eacl/snapshot-thread-violation
              :backend (get-in basis [:identity :backend])
              :phase :snapshot-release
              :constraint :acquiring-thread}))))
      (let [released? (compare-and-set! (:release-state basis)
                                        :open :released)]
        (when released?
          (request-counters/add! :releases))
        released?))))

(defn- public-basis
  [basis]
  (basis-open! basis)
  (assoc
   (select-keys (:identity basis)
                [:backend :source-id :branch :source-lifecycle
                 :revision :exact-locator])
   :kind (:basis-kind basis)))

(defn- basis-token*
  "The causal token of a retained basis.

  A token is a function of the basis identity, the second it is issued in,
  the token lifetime and the signing key. The basis keeps the last token it
  issued with those inputs, so asking again within the same second, under the
  same captured keyring and format options, returns that token instead of
  encoding and signing an equal one."
  [runtime basis]
  (basis-open! basis)
  (let [;; The token reads one option. The runtime holds it directly, so the
        ;; whole options map is not rebuilt for it.
        configured (:zed-token-format-options
                    (or (get runtime prepared-runtime-options-key) runtime))
        format-options (secure/capture-keyring configured)
        keyring-snapshot (:keyring-snapshot format-options)
        issued-at (causal-token/now-seconds)
        identity (or (get-in basis [:speculative :committed-root])
                     (:identity basis))
        memo (:token-memo basis)
        remembered (some-> memo deref)]
    (if (and remembered
             (= issued-at (:issued-at remembered))
             (identical? identity (:identity remembered))
             (identical? configured (:configured remembered))
             (identical? keyring-snapshot (:keyring-snapshot remembered)))
      (:token remembered)
      (let [token
            (consistency-v3/selected-basis-token
             identity
             {:format-options format-options
              :issued-at issued-at})]
        (when memo
          (reset! memo {:issued-at issued-at
                        :identity identity
                        :configured configured
                        :keyring-snapshot keyring-snapshot
                        :token token}))
        token))))

(defn- basis-token-data
  [runtime basis token source]
  (let [identity (:identity basis)
        expected-scope
        (select-keys identity
                     [:backend :source-id :source-lifecycle :branch])]
    (try
      (causal-token/token-data
       (:zed-token-format-options (runtime-options runtime)) expected-scope token)
      (catch #?(:clj clojure.lang.ExceptionInfo :cljs cljs.core.ExceptionInfo)
             error
        (if (= :scope-mismatch (:reason (ex-data error)))
          (throw
           (ex-info
            "Consistency token names another authorization basis."
            {:type :eacl.consistency/basis-conflict
             :eacl/error :eacl.consistency/basis-conflict
             :source source}
            error))
          (throw error))))))

(defn- snapshot-request-token-data
  [runtime basis descriptor token]
  (let [selection (:selection basis)
        selected-request-token (:request-token selection)]
    (if (and (::transient-acl-selection? (runtime-options runtime))
             (= descriptor (:descriptor selection))
             (map? selected-request-token))
      ;; Transient ACL selection has already authenticated this exact raw
      ;; descriptor against the selected source scope. Reuse that immutable
      ;; payload instead of repeating signature, expiry, and scope work in the
      ;; delegated Snapshot read. Public retained Snapshots never carry the
      ;; private marker and therefore still authenticate every per-read token.
      selected-request-token
      (basis-token-data runtime basis token :token))))

(defn- assert-snapshot-consistency!
  [runtime basis request]
  (basis-open! basis)
  (let [descriptor (consistency/descriptor (:consistency request))
        {:keys [mode token]} descriptor
        identity (:identity basis)
        request-token
        (case mode
          :minimize-latency nil

          :fully-consistent
          (when-not (::transient-acl-selection? (runtime-options runtime))
            (throw
             (ex-info
              "Fully consistent reads require selection through an acl."
              {:type :eacl.consistency/selection-required
               :eacl/error :eacl.consistency/selection-required
               :capability :snapshot-selection
               :target :snapshot})))

          :at-least-as-fresh
          (let [requested
                (snapshot-request-token-data runtime basis descriptor token)
                actual (:revision identity)]
            (when (< actual (:revision requested))
              (throw
               (ex-info
                "The retained snapshot is behind the requested freshness floor."
                {:type :eacl.consistency/freshness-unavailable
                 :eacl/error :eacl.consistency/freshness-unavailable
                 :reason :snapshot-behind
                 :requested-revision (:revision requested)
                 :actual-revision actual})))
            requested)

          :at-exact-snapshot
          (let [requested
                (snapshot-request-token-data runtime basis descriptor token)]
            (when-not (= (select-keys requested [:revision :exact-locator])
                         (select-keys identity [:revision :exact-locator]))
              (throw
               (ex-info
                "Consistency token names another authorization basis."
                {:type :eacl.consistency/basis-conflict
                 :eacl/error :eacl.consistency/basis-conflict
                 :source :token})))
            requested))]
    ;; Retained Snapshots do not select again per read, but cursor validation
    ;; still needs the authenticated consistency facts from this read rather
    ;; than the descriptor that happened to create the Snapshot.
    {:descriptor descriptor
     :request-token request-token}))

(defn- snapshot-opts
  [runtime basis]
  (let [opts (runtime-options runtime)
        ;; A retained Snapshot keeps its immutable source basis. Consult live
        ;; state only for source replacement or a real answer-store rotation;
        ;; content-revision bookkeeping must not rebuild the runtime map.
        current-runtime-lifecycle
        (or (some-> (:runtime-lifecycle-state opts) deref)
            (:runtime-cache-lifecycle opts))
        current-lifecycle (:source-lifecycle current-runtime-lifecycle)
        retained-lifecycle (get-in basis [:identity :source-lifecycle])
        retired?
        (or (not= current-lifecycle retained-lifecycle)
            (not (identical? (:source-incarnation basis)
                             (:source-incarnation
                              current-runtime-lifecycle))))
        opts
        (if (and (not retired?)
                 current-runtime-lifecycle
                 (not (identical?
                       (:basis-cache-store current-runtime-lifecycle)
                       (:basis-cache-store opts))))
          ;; Narrow answer-cache clearing deliberately preserves the source
          ;; incarnation while installing a new basis/continuation store.
          ;; Ordinary cache publication only replaces the lifecycle record to
          ;; advance :content-revision; its installed stores remain identical
          ;; and require no reattachment on the next retained read.
          (attach-runtime-cache-lifecycle opts current-runtime-lifecycle)
          opts)]
    (cond-> (assoc opts
                   ::retained-basis basis
                   :evaluation-time-ms (:evaluation-time-ms basis)
                   :authorization-target-kind
                   (if (::transient-acl-selection? opts)
                     :acl
                     :snapshot))
      (:speculative basis)
      ;; Prospective state may read an already committed, proof-carrying
      ;; managed entry after disjointness validation, but no result or derived
      ;; artifact from the prospective value may outlive this operation.
      (assoc :speculative-context (:speculative basis)
             :populate-cache-request? false
             :continuation-cache-request? false
             :continuation-cache-store nil
             :cursor-codec-cache nil
             :cursor-construction-cache nil
             :derived-schema-caches (derived-schema/store))

      retired?
      ;; Lifecycle rotation makes every old registry generation unreachable
      ;; to the live Acl. A retained immutable snapshot remains evaluable, but
      ;; it must not repopulate the cleared runtime under its old lineage.
      (assoc :basis-cache-store nil
             :cache-lifecycle nil
             :qualifier-decode-cache nil
             :continuation-cache-store nil
             :cursor-codec-cache nil
             :cursor-construction-cache nil
             :derived-schema-caches (derived-schema/store)
             :managed-cache-enabled? false
             ::retired-basis? true))))

(defn- read-current-schema
  [api source opts request]
  (let [opts (ensure-execution-contract opts :read-schema request)]
    (with-selected-context
      api source opts (:consistency request)
      (fn [request-context]
        (execution/check! (:execution-contract opts) :schema-read)
        (let [selected-opts (selected-cache-options opts request-context)
              schema
              (call-with-request-schema-cache
               selected-opts
               #((get-in api [:schema :read-schema])
                 (context-db request-context)))]
          (execution/check! (:execution-contract opts)
                            :schema-read-complete)
          ;; The identity Relation behind `self` is EACL's own, not part of
          ;; the schema the caller wrote.
          (cond-> schema
            (sequential? (:relations schema))
            (update :relations
                    (fn [relations]
                      (into []
                            (remove #(= expression/self-relation
                                        (:eacl.relation/relation-name %)))
                            relations)))))))))

(defn- make-basis
  [{:keys [adapter selected-snapshot semantic-identity selection
           historical-basis? execution-constraints
           maximum-snapshot-retention-ms runtime-options
           source-incarnation speculative evaluation-time-ms]}]
  (->Basis adapter selected-snapshot semantic-identity selection
           (if speculative :speculative (:basis-kind semantic-identity))
           historical-basis?
           (or execution-constraints
               source/default-execution-constraints)
           (atom :open)
           #?(:clj (Thread/currentThread) :cljs nil)
           (monotonic-millis)
           maximum-snapshot-retention-ms
           (or source-incarnation
               (get-in runtime-options
                       [:runtime-cache-lifecycle :source-incarnation]))
           speculative
           (or evaluation-time-ms (:evaluation-time-ms runtime-options))
           (atom nil)))

(defn- snapshot-populate-cache?
  [basis requested?]
  (and (nil? (:speculative basis)) requested?))

(defn- snapshot-read-opts
  [runtime basis request]
  (let [selection (assert-snapshot-consistency! runtime basis request)]
    (assoc (snapshot-opts runtime basis)
           ::retained-read-selection
           ;; Preserve basis-selection facts used by raw-DB/source isolation;
           ;; only the request descriptor and authenticated token are per-read.
           (merge (:selection basis) selection))))

(defrecord Snapshot [runtime basis api]
  IAuthorizationReader
  (-check-permission [_ {:keys [subject permission resource consistency]
                         :as request}]
    (eacl/validate-reader-request! :check-permission request)
    (let [read-opts (snapshot-read-opts runtime basis request)
          {:keys [cache-enabled? populate-cache?]}
          (request-cache-controls request)]
      (check-permission
       api nil
       (assoc read-opts
              :request-operation :check-permission
              :execution-request request
              :completed-cache-request? cache-enabled?
              :populate-cache-request?
              (snapshot-populate-cache? basis populate-cache?))
       subject permission resource
       (or consistency consistency/minimize-latency))))
  (-read-schema [_ request]
    (eacl/validate-reader-request! :read-schema request)
    (read-current-schema api nil
                         (snapshot-read-opts runtime basis request)
                         request))
  (-read-relationships [_ request]
    (eacl/validate-reader-request! :read-relationships request)
    (let [read-opts (snapshot-read-opts runtime basis request)
          {:keys [cache-enabled? populate-cache?]}
          (request-cache-controls request)]
      (read-relationships
       api nil
       (assoc read-opts
              :completed-cache-request? cache-enabled?
              :populate-cache-request?
              (snapshot-populate-cache? basis populate-cache?))
       (dissoc request :cache? :populate-cache?))))
  (-lookup-resources [_ request]
    (eacl/validate-reader-request! :lookup-resources request)
    (let [read-opts (snapshot-read-opts runtime basis request)
          {:keys [cache-enabled? populate-cache?]}
          (request-cache-controls request)]
      (lookup-resources
       api nil
       (assoc read-opts
              :completed-cache-request? cache-enabled?
              :populate-cache-request?
              (snapshot-populate-cache? basis populate-cache?)
              :continuation-cache-request? cache-enabled?)
       (dissoc request :cache? :populate-cache?))))
  (-lookup-subjects [_ request]
    (eacl/validate-reader-request! :lookup-subjects request)
    (let [read-opts (snapshot-read-opts runtime basis request)
          {:keys [cache-enabled? populate-cache?]}
          (request-cache-controls request)]
      (lookup-subjects
       api nil
       (assoc read-opts
              :completed-cache-request? cache-enabled?
              :populate-cache-request?
              (snapshot-populate-cache? basis populate-cache?)
              :continuation-cache-request? cache-enabled?)
       (dissoc request :cache? :populate-cache?))))
  (-count-resources [_ request]
    (eacl/validate-reader-request! :count-resources request)
    (let [read-opts (snapshot-read-opts runtime basis request)
          {:keys [cache-enabled? populate-cache?]}
          (request-cache-controls request)]
      (count-resources
       api nil
       (assoc read-opts
              :completed-cache-request? cache-enabled?
              :populate-cache-request?
              (snapshot-populate-cache? basis populate-cache?))
       (dissoc request :cache? :populate-cache?))))
  (-count-subjects [_ request]
    (eacl/validate-reader-request! :count-subjects request)
    (let [read-opts (snapshot-read-opts runtime basis request)
          {:keys [cache-enabled? populate-cache?]}
          (request-cache-controls request)]
      (count-subjects
       api nil
       (assoc read-opts
              :completed-cache-request? cache-enabled?
              :populate-cache-request?
              (snapshot-populate-cache? basis populate-cache?))
       (dissoc request :cache? :populate-cache?))))
  (-expand-permission-tree [_ request]
    (eacl/validate-reader-request! :expand-permission-tree request)
    (let [read-opts (snapshot-read-opts runtime basis request)
          {:keys [cache-enabled? populate-cache?]}
          (request-cache-controls request)]
      (expand-permission-tree
       api nil (assoc read-opts
                      :completed-cache-request? cache-enabled?
                      :populate-cache-request?
                      (snapshot-populate-cache? basis populate-cache?))
       (dissoc request :cache? :populate-cache?))))

  IBatchedAuthorization
  (-check-permissions [_ request]
    (check-permissions api nil
                       (snapshot-read-opts runtime basis request)
                       request))

  ISpeculativeAuthorization
  (-with [this tx-data]
    (speculative-with-snapshot this tx-data))
  (-with-schema [this schema options]
    (speculative-with-schema-snapshot this schema options))
  (-tx-relationship [this update]
    (snapshot-tx-relationship this update))
  (-speculative-diagnostics [_]
    (basis-open! basis)
    (if-let [speculative (:speculative basis)]
      (:diagnostics speculative)
      (typed-capability-error! :speculative-diagnostics :ordinary-snapshot)))

  IRelationshipPlanning
  (-tx-relationships [this request]
    (snapshot-tx-relationships this request))

  IAuthorizationSnapshot
  (-basis [_] (public-basis basis))
  (-basis-token [_] (basis-token* runtime basis))
  (-release! [_] (release-basis! basis))
  (-released? [_] (basis-released? basis)))

(defn- writable!
  [writer]
  (or writer (typed-capability-error! :write :acl)))

(defn- make-writer-role
  [api conn source options runtime]
  (backend-writer/make-writer
   {:id (:backend-id api)
    :state {:conn conn :source source :options options
            :runtime runtime :api api
            :qualified-writer (delay (when-let [factory (:qualified-writer api)] (factory conn)))}
    :max-attempts (or (:writer-max-attempts api) 1)
    :max-transaction-size
    (or (:writer-max-transaction-size api)
        backend/maximum-exact-integer)
    :operations
    {:transact! (:transact! api)
     :write-schema! (get-in api [:schema :write-schema!])
     :schema-generation (get-in api [:schema :generation])
     :plan-relationship-update
     (get-in api [:impl :tx-update-relationship])
     :plan-delete-object
     (fn [db object-eid]
       ((or (when *qualified-authorization-enabled?*
              (get-in api [:impl :object-relationship-retractions]))
            (get-in api [:impl :tx-delete-object-stream])
            (get-in api [:impl :tx-delete-object])) db object-eid))
     :prepare-relationship-tx
     (or (:prepare-relationship-tx api)
         (fn [_db tx-data]
           (relationship-commit-preconditions-first tx-data)))
     :relation-id (get-in api [:impl :relationship-relation-id])
     :affected-relations (get-in api [:impl :affected-relation-ids])
     :retraction-count (:relationship-retraction-count api)
     :contention? (or (:writer-contention? api) (constantly false))}}))

(defn- current-writer-options
  [writer]
  (let [{:keys [runtime options]} (backend-writer/state writer)]
    (if runtime
      (merge options (runtime-options runtime))
      options)))

(defn- relationship-contention!
  [writer attempts cause]
  (throw
   (ex-info
    "EACL mutation could not obtain a stable schema/relation generation."
    {:type :eacl/relationship-contention
     :eacl/error :eacl/relationship-contention
     :backend (backend-writer/backend-id writer)
     :attempts attempts}
    cause)))

(defn- transaction-size-exceeded!
  [writer actual]
  (throw
   (ex-info
    "Planned authorization transaction exceeds the writer's declared limit."
    {:type :eacl/transaction-size-exceeded
     :eacl/error :eacl/transaction-size-exceeded
     :backend (backend-writer/backend-id writer)
     :actual actual
     :maximum (backend-writer/max-transaction-size writer)})))

(defn- invalid-public-request!
  [operation message data]
  (throw
   (ex-info
    message
    (merge {:type :eacl/invalid-request
            :eacl/error :eacl/invalid-request
            :operation operation}
           data))))

(defn- validate-closed-request!
  [operation request required-keys known-keys]
  (when-not (map? request)
    (invalid-public-request!
     operation "A public operation requires a request map."
     {:reason :invalid-request-shape :value request}))
  (when-let [unknown-keys (seq (remove known-keys (keys request)))]
    (invalid-public-request!
     operation "A public operation received unknown request keys."
     {:reason :unknown-request-key
      :unknown-keys (vec unknown-keys)
      :known-keys known-keys}))
  (when-let [missing-keys
             (seq (remove #(contains? request %) required-keys))]
    (invalid-public-request!
     operation "A public operation is missing required request keys."
     {:reason :missing-request-key
      :missing-keys (vec missing-keys)}))
  request)

(defn- validate-update-request!
  [operation request]
  (validate-closed-request!
   operation request #{:updates} #{:updates :tx-data})
  (when-not (sequential? (:updates request))
    (invalid-public-request!
     operation ":updates must be a sequential collection."
     {:reason :invalid-request-shape
      :position :updates
      :value (:updates request)}))
  request)

(defn- validate-delete-object-request!
  [request]
  (validate-closed-request!
   :delete-object! request #{} #{:object :native-eid})
  (when (= (contains? request :object)
           (contains? request :native-eid))
    (invalid-public-request!
     :delete-object!
     "Object deletion requires exactly one public object or native entity ID."
     {:reason :ambiguous-object-identity
      :present-keys (vec (filter #(contains? request %)
                                 [:object :native-eid]))}))
  (when (contains? request :object)
    (let [object (:object request)]
      (when-not (and (map? object)
                     (every? #{:type :id :relation} (keys object))
                     (keyword? (:type object))
                     (contains? object :id)
                     (some? (:id object)))
        (invalid-public-request!
         :delete-object!
         "Object deletion requires a typed public object with a non-nil ID."
         {:reason :invalid-object-shape
          :position :object
          :value object}))
      (when (some? (:relation object))
        (invalid-public-request!
         :delete-object!
         "EACL does not support subject#relation object identities."
         {:reason :unsupported-subject-relation
          :position :object
          :relation (:relation object)}))))
  request)

(defn ^:no-doc validate-public-snapshot-options!
  "Rejects protocol-level attempts to replace trusted client dependencies.

  The public snapshot API has no options map. The protocol retains its legacy
  arity for implementers, but the shared client accepts only the empty map."
  [options]
  (validate-closed-request! :snapshot options #{} #{})
  options)

(defn- call-with-writer-basis
  [writer f]
  (let [{:keys [source api]} (backend-writer/state writer)
        options (current-writer-options writer)]
    (with-selected-basis
      api source options consistency/minimize-latency f)))

(defn- submit-writer-tx!
  [writer tx-data]
  (let [{:keys [conn]} (backend-writer/state writer)]
    (request-counters/add! :writer-submissions)
    ((backend-writer/operation writer :transact!)
     conn {:tx-data (vec tx-data)})))

(defn- validate-relationship-write-schema!
  "Schema-name and subject-form validation for one relationship update. The
  reserved wildcard ID is a subject only; `T:*` must be a declared branch."
  [schema relationship]
  (let [public (fn [object]
                 ;; An internalized endpoint keeps its public identity.
                 (or (:eacl.relationship/public-object object) object))
        subject (public (:subject relationship))
        resource (public (:resource relationship))]
    (wildcard/require-concrete! :write-relationships :resource resource)
    (schema-errors/validate-relationship-write!
     schema :write-relationships
     {:resource-type (:type resource)
      :subject-type (:type subject)
      :relation (:relation relationship)
      :wildcard? (wildcard/object? subject)})))

(defn- writer-write-ordinary-relationships!
  [writer updates app-datoms]
  (let [{:keys [api]} (backend-writer/state writer)
        options (current-writer-options writer)
        validate-operation!
        (get-in api [:impl :validate-relationship-operation!])
        plan-update
        (backend-writer/operation writer :plan-relationship-update)
        prepare
        (backend-writer/operation writer :prepare-relationship-tx)
        contention?
        (backend-writer/operation writer :contention?)
        updates (vec updates)]
    ;; Shape and operation validation precede acquisition. A malformed batch
    ;; cannot observe source state or enter a retry loop.
    (doseq [{:keys [operation]} updates]
      (validate-operation! operation))
    (loop [attempt 1]
      (let [outcome
            (try
              {:value
               (let [{:keys [tx-data no-op-response]}
                     (call-with-writer-basis
                      writer
                      (fn [{:keys [db selection]}]
                        (let [schema
                              ((get-in api [:schema :read-schema]) db)
                              _
                              (doseq [{:keys [relationship]} updates]
                                (validate-relationship-write-schema!
                                 schema relationship))
                              internal-updates
                              (relationship-mutations/coalesce-updates
                               (S/transform
                                [S/ALL :relationship]
                                #(spice-relationship->internal db options %)
                                updates))
                              raw-tx
                              (->> internal-updates
                                   (mapcat #(plan-update db %))
                                   (remove nil?)
                                   distinct
                                   vec)
                              tx-data
                              (when (or (seq raw-tx) (seq app-datoms))
                                (vec (prepare db (into raw-tx app-datoms))))]
                          (if (seq tx-data)
                            {:tx-data tx-data}
                            {:no-op-response
                             (write-response-for-revision
                              api (:native-revision selection)
                              options)}))))]
                 ;; An owned planning basis (notably Datalevin's read
                 ;; transaction) is released before the writer can block on a
                 ;; commit. The fully realized plan is the only value crossing
                 ;; this boundary.
                 (if-not tx-data
                   no-op-response
                   ;; Relationship batches retain their documented atomic
                   ;; semantics. The declared transaction-size bound governs
                   ;; the only operation the shared contract permits to split:
                   ;; delete-object!. Silently partitioning relationship
                   ;; updates would make create/touch/delete batch validation
                   ;; race across commits.
                   (let [report (submit-writer-tx! writer tx-data)]
                     (committed-write-response
                      api (:db-after report) options))))}
              (catch #?(:clj Throwable :cljs :default) error
                {:error error}))]
        (if-let [error (:error outcome)]
          (if (contention? error)
            (if (< attempt (backend-writer/max-attempts writer))
              (recur (inc attempt))
              (relationship-contention! writer attempt error))
            (throw error))
          (:value outcome))))))

(defn- publication-schema
  "The authorization schema a write validates against, read once per schema
  generation.

  Reading it queries every Relation and permission definition and validates
  every stored permission expression, which dominated small writes. The
  result is kept in the client's derived-schema partitions for the selected
  basis, keyed like the read path's (`request-schema`): the complete source
  identity, the stored schema generation and the effective expression limits.
  It has its own `:authorization-schema` slot, so what a write stores never
  stands in for the schema a read request derives. Without a store, basis
  identity or generation, the partitions are request-local."
  [api {:keys [db adapter basis-identity]} options]
  (engine/memoized-derived!
   (:authorization-schema
    (engine/schema-cache-for!
     (:derived-schema-caches options) adapter basis-identity
     (backend/invoke adapter :schema-generation)))
   #((get-in api [:schema :read-authorization-schema]) db)))

(defn- writer-schema-basis
  "The schema inputs of a writer's selected basis."
  [{:keys [db adapter semantic-identity]}]
  {:db db :adapter adapter :basis-identity semantic-identity})

(defn- qualified-publication-entries
  [api {:keys [db] :as basis} options updates]
  (let [schema (qualified-schema! api db (publication-schema api basis options)
                                  (:caveat-evaluator options))
        resolve-input (get-in api [:impl :relationship-publication-input])
        generation ((get-in api [:schema :generation]) db)
        internal-updates
        (relationship-mutations/coalesce-updates
         (mapv (fn [update]
                 (update-in update [:relationship] #(spice-relationship->internal db options %))) updates))]
    (when-not (ifn? resolve-input)
      (typed-capability-error! :qualified-relationship-publication (:backend-id api)))
    (mapv
     (fn [{:keys [operation relationship] :as update}]
       (validate-relationship-write-schema! schema relationship)
       (let [input (resolve-input db relationship)
             name (:caveat relationship)
             caveat (when (and name (not= :delete operation))
                      (or ((:entid api) db [:eacl.caveat/name name])
                          (throw (ex-info "Relationship names an unknown Caveat."
                                          {:type :eacl/unknown-caveat :eacl/error :eacl/unknown-caveat
                                           :caveat name}))))
             value (when-not (= :delete operation)
                     (cond-> (select-keys relationship [:caveat-context :valid-until-ms])
                       caveat (assoc :caveat caveat)))]
         (cond-> (assoc input :operation operation :value (not-empty value) :schema-generation generation)
           (contains? update :prepared-qualifier)
           (assoc :prepared-qualifier (:prepared-qualifier update)))))
     internal-updates)))

(defn- writer-write-qualified-relationships!
  [writer updates app-datoms]
  (let [{:keys [api qualified-writer]} (backend-writer/state writer)
        native-writer (or (some-> qualified-writer deref)
                          (typed-capability-error! :qualified-relationship-publication (:backend-id api)))
        options (current-writer-options writer)
        contention? (backend-writer/operation writer :contention?)]
    (loop [attempt 1]
      (let [outcome
            (try
              (let [entries (call-with-writer-basis
                             writer #(qualified-publication-entries api (writer-schema-basis %) options updates))
                    prepared (qualified-writes/prepare-batch! native-writer entries)
                    plan (qualified-writes/plan-batch-current native-writer prepared app-datoms)
                    tx-data (:tx-data plan)]
                {:value (if (seq tx-data)
                          (let [report (submit-writer-tx! writer tx-data)]
                            (committed-write-response api (:db-after report) options))
                          (call-with-writer-basis
                           writer #(write-response-for-revision api (get-in % [:selection :native-revision]) options)))})
              (catch #?(:clj Throwable :cljs :default) error {:error error}))]
        (if-let [error (:error outcome)]
          (if (or (contention? error)
                  (= :prepared-schema-changed (:reason (ex-data error))))
            (if (< attempt (backend-writer/max-attempts writer))
              (recur (inc attempt))
              (relationship-contention! writer attempt error))
            (if (= :relationship-conflict (:reason (ex-data error)))
              (relationship-mutations/conflict! nil)
              (throw error)))
          (:value outcome))))))

(defn- writer-write-relationships!
  [writer request]
  (validate-update-request! :write-relationships! request)
  (let [{:keys [updates tx-data] :or {tx-data []}} request
        updates (relationship-mutations/normalize-public-updates (vec updates))
        app-datoms (qualified-writes/application-datoms tx-data #{})]
    (when (and (not *qualified-authorization-enabled?*)
               (some #(seq (select-keys (:relationship %) relationship-mutations/qualifier-keys)) updates))
      (typed-capability-error! :qualified-relationship-publication (backend-writer/backend-id writer)))
    (if *qualified-authorization-enabled?*
      (writer-write-qualified-relationships! writer updates app-datoms)
      (writer-write-ordinary-relationships! writer updates app-datoms))))

(defn- writer-prepare-relationship! [writer relationship]
  (let [relationship (relationship-mutations/normalize-relationship relationship)
        {:keys [api qualified-writer]} (backend-writer/state writer)]
    (when-not *qualified-authorization-enabled?*
      (typed-capability-error! :qualified-relationship-publication (:backend-id api)))
    (let [native-writer (or (some-> qualified-writer deref)
                            (typed-capability-error! :qualified-relationship-publication (:backend-id api)))
          options (current-writer-options writer)
          entries (call-with-writer-basis
                   writer #(qualified-publication-entries api (writer-schema-basis %) options
                                                          [{:operation :touch :relationship relationship}]))]
      (:value (first (qualified-writes/prepare-batch! native-writer entries true))))))

(defn- writer-discard-prepared-relationship! [writer prepared]
  (when prepared
    (let [{:keys [api qualified-writer]} (backend-writer/state writer)
          native-writer (or (some-> qualified-writer deref)
                            (typed-capability-error! :qualified-relationship-publication (:backend-id api)))]
      (qualified-writes/cleanup! native-writer prepared))))

(defn- largest-fitting-prepared-batch
  "Returns a non-empty final transaction no larger than the writer limit.

  `raw-ops` may be a lazy native scan. At most limit+1 raw operations are
  realized, and preparation is binary-searched because schema/relation guards
  can make the final transaction larger than its raw slice."
  [writer db raw-ops qualified-writer]
  (let [raw-ops (if qualified-writer (filter qualified-writes/relationship-retraction? raw-ops) raw-ops)
        limit (backend-writer/max-transaction-size writer)
        prepare (if qualified-writer
                  #(qualified-writes/plan-retraction-batch qualified-writer %1 %2)
                  (backend-writer/operation writer :prepare-relationship-tx))
        sampled (if (counted? raw-ops)
                  (let [raw-count (count raw-ops)]
                    (vec (if (<= raw-count limit)
                           raw-ops
                           (take (inc limit) raw-ops))))
                  (vec (take (inc limit) raw-ops)))
        more-raw? (> (count sampled) limit)
        candidates (if more-raw? (subvec sampled 0 limit) sampled)]
    (when (seq candidates)
      (let [prepared-prefix
            (fn [n]
              (vec (prepare db (subvec candidates 0 n))))
            all-prepared (prepared-prefix (count candidates))]
        (if (<= (count all-prepared) limit)
          {:tx-data all-prepared
           :raw-count (count candidates)
           :basis-exhausted? (not more-raw?)}
          (loop [low 1
                 high (dec (count candidates))
                 best nil]
            (if (> low high)
              (if best
                (assoc best :basis-exhausted? false)
                (transaction-size-exceeded!
                 writer (count (prepared-prefix 1))))
              (let [mid (quot (+ low high) 2)
                    prepared (prepared-prefix mid)]
                (if (<= (count prepared) limit)
                  (recur (inc mid) high
                         {:tx-data prepared :raw-count mid})
                  (recur low (dec mid) best))))))))))

(defn- wildcard-type-deletion
  "The wildcard subject entity is shared by every type's wildcard. Deleting
  `T:*` keeps only the endpoint retractions whose subject type is T; other
  transaction data (guards and generation stamps) is unchanged."
  [subject-type ops]
  (filter
   (fn [op]
     (if (and (vector? op) (= :db/retract (first op)) (= 4 (count op))
              (contains? relationship-storage/attributes (nth op 2)))
       (let [value (nth op 3)]
         (= subject-type
            (if (= relationship-storage/forward-attribute (nth op 2))
              (nth value 0 nil)
              (nth value 2 nil))))
       true))
   ops))

(defn- writer-delete-object!
  "Removes every relationship touching object in final-transaction-bounded
  batches. Each contention retry reacquires and replans from a fresh basis.
  For `T:*` it removes every relationship whose subject is that wildcard."
  [writer request]
  (validate-delete-object-request! request)
  (let [{:keys [object native-eid]} request
        {:keys [api qualified-writer]} (backend-writer/state writer)
        native-writer (when *qualified-authorization-enabled?*
                        (or (some-> qualified-writer deref)
                            (typed-capability-error! :qualified-relationship-publication (:backend-id api))))
        options (current-writer-options writer)
        plan-delete
        (let [plan (backend-writer/operation writer :plan-delete-object)]
          (if (wildcard/object? object)
            (fn [db object-eid]
              (wildcard-type-deletion (:type object) (plan db object-eid)))
            plan))
        contention?
        (backend-writer/operation writer :contention?)
        retraction-count
        (backend-writer/operation writer :retraction-count)]
    (loop [retracted 0
           last-response nil]
      (let [batch-outcome
            (loop [attempt 1]
              (let [outcome
                    (try
                      {:value
                       (let [planned
                             (call-with-writer-basis
                              writer
                              (fn [{:keys [db selection]}]
                                (let [object-eid
                                      (if (some? native-eid)
                                        native-eid
                                        ((:object->entid options) db object))
                                      fitted
                                      (largest-fitting-prepared-batch
                                       writer db
                                       (plan-delete db object-eid) native-writer)]
                                  (if-not fitted
                                    {:done? true
                                     :response
                                     (or last-response
                                         (write-response-for-revision
                                          api (:native-revision selection)
                                          options))}
                                    fitted))))]
                         (if-not (:tx-data planned)
                           planned
                           (let [report
                                 (submit-writer-tx!
                                  writer (:tx-data planned))
                                 db-after (:db-after report)]
                             {:done? (:basis-exhausted? planned)
                              :response
                              (committed-write-response
                               api db-after options)
                              :retracted
                              (retraction-count
                               db-after (:tx-data report))})))}
                      (catch #?(:clj Throwable :cljs :default) error
                        {:error error}))]
                (if-let [error (:error outcome)]
                  (if (contention? error)
                    (if (< attempt (backend-writer/max-attempts writer))
                      (recur (inc attempt))
                      (relationship-contention! writer attempt error))
                    (throw error))
                  (:value outcome))))
            retracted (+ retracted (or (:retracted batch-outcome) 0))
            response (:response batch-outcome)]
        (if (:done? batch-outcome)
          (assoc response :retracted-datoms retracted)
          (recur retracted response))))))

(defn- qualified-schema-options [api db source options]
  (if *qualified-authorization-enabled?*
    (do
      (qualified-schema!
       api db
       (expression-resolver/validate-schema source (:expression-limits options) {:allow-caveats? true})
       (:caveat-evaluator options))
      {:allow-caveats? true})
    {:allow-caveats? false}))

(defn- write-schema-through!
  [writer {:keys [schema] :as request}]
  (validate-closed-request!
   :write-schema! request #{:schema}
   #{:schema :orphan-policy})
  (when (= :retain-inert (:orphan-policy request))
    (throw
     (ex-info
      ":orphan-policy :retain-inert is available only through eacl/with-schema."
      {:type :eacl.schema/invalid-orphan-policy
       :eacl/error :eacl.schema/invalid-orphan-policy
       :orphan-policy :retain-inert
       :operation :write-schema!})))
  (let [schema-string schema]
    (require-operator-expression-writes-enabled! schema-string)
    (let [{:keys [conn api]} (backend-writer/state writer)
          options (current-writer-options writer)
          write-schema! (backend-writer/operation writer :write-schema!)
          contention? (backend-writer/operation writer :contention?)
          result
          (loop [attempt 1]
            (let [outcome
                  (try
                    (let [{:keys [expected-generation admission]}
                          (call-with-writer-basis
                           writer
                           (fn [{:keys [db]}]
                             {:expected-generation ((backend-writer/operation writer :schema-generation) db)
                              :admission (qualified-schema-options api db schema-string options)}))]
                      {:value
                       (write-schema!
                        conn schema-string
                        (merge
                         (select-keys options
                                      [:token-ttl-seconds :expression-limits])
                         (select-keys request
                                      [:orphan-policy]) admission)
                        expected-generation)})
                    (catch #?(:clj Throwable :cljs :default) error
                      {:error error}))]
              (if-let [error (:error outcome)]
                (if (contention? error)
                  (if (< attempt (backend-writer/max-attempts writer))
                    (recur (inc attempt))
                    (relationship-contention! writer attempt error))
                  (throw error))
                (:value outcome))))]
      (when-not (:eacl.schema/no-op? result)
      ;; Exact keys already include the new immutable basis and managed keys
      ;; include the certified schema generation. Retaining bounded historical
      ;; entries is safe and avoids an obsolete whole-cache flush.
        (request-counters/add! :writer-submissions))
      (merge result
             (if (:eacl.schema/no-op? result)
               (write-response api (:eacl.schema/db-after result) options)
               (committed-write-response
                api (:eacl.schema/db-after result) options))))))

(defn- speculative-capability!
  [api capability]
  (throw
   (ex-info
    "Backend does not support this speculative operation."
    {:type :eacl/unsupported-capability
     :eacl/error :eacl/unsupported-capability
     :backend (:backend-id api)
     :capability capability})))

(defn- relation-coordinate
  [api db relation-id]
  (when-let [coordinate-fn (get-in api [:impl :relation-coordinate])]
    (coordinate-fn db relation-id)))

(defn- empty-speculative-effects
  []
  {:complete? true
   :relationships #{}
   :schema-components #{}
   :other #{}})

(defn- union-speculative-effects
  [parent child]
  {:complete? (and (:complete? parent) (:complete? child))
   :relationships
   (set/union (:relationships parent) (:relationships child))
   :schema-components
   (set/union (:schema-components parent) (:schema-components child))
   :other (set/union (:other parent) (:other child))})

(defn- emitted-effects
  [api {:keys [db-before db-after tx-data]}]
  (let [normalize (:normalize-report-datom api)
        schema-storage? (:schema-storage-datom? api)
        transaction-datom? (:transaction-datom? api)
        relation-version-attribute (:relation-version-attribute api)]
    (when-not (and (fn? normalize)
                   (fn? schema-storage?)
                   (fn? transaction-datom?))
      (speculative-capability! api :native-with-effect-certificate))
    (reduce
     (fn [effects raw-datom]
       (let [{:keys [e a v added] :as datom}
             (normalize db-before db-after raw-datom)]
         (cond
           (schema-storage? db-before db-after datom)
           (throw
            (ex-info
             "Generic eacl/with cannot mutate EACL permission-schema storage; use eacl/with-schema."
             {:type :eacl.speculative/schema-mutation
              :eacl/error :eacl.speculative/schema-mutation
              :attribute a
              :operation :with
              :use :with-schema}))

           (transaction-datom? datom)
           effects

           (contains? relationship-storage/attributes a)
           (let [relation-id (when (and (vector? v) (< 1 (count v)))
                               (nth v 1))
                 coordinate
                 (or (when (false? added)
                       (relation-coordinate api db-before relation-id))
                     (relation-coordinate api db-after relation-id)
                     (relation-coordinate api db-before relation-id))]
             (if coordinate
               (update effects :relationships conj coordinate)
               (-> effects
                   (assoc :complete? false)
                   (update :other conj :unknown-relationship-coordinate))))

           (= relation-version-attribute a)
           (if-let [coordinate
                    (or (when (false? added)
                          (relation-coordinate api db-before e))
                        (relation-coordinate api db-after e)
                        (relation-coordinate api db-before e))]
             (update effects :relationships conj coordinate)
             (-> effects
                 (assoc :complete? false)
                 (update :other conj :unknown-relation-version-target)))

           :else
           ;; Application identity, existence, ordering, and externalization
           ;; are deliberately not guessed from arbitrary attributes.
           (-> effects
               (assoc :complete? false)
               (update :other conj :unclassified-application-datom)))))
     (empty-speculative-effects)
     tx-data)))

(defn- validate-native-with-report!
  [api report]
  (when-not (and (map? report)
                 (some? (:db-before report))
                 (some? (:db-after report))
                 (seqable? (:tx-data report)))
    (throw
     (ex-info
      "Backend native-with returned an incomplete transaction report."
      {:type :eacl/backend-contract-violation
       :eacl/error :eacl/backend-contract-violation
       :backend (:backend-id api)
       :operation :native-with
       :required #{:db-before :db-after :tx-data}})))
  (update report :tx-data vec))

(defn- speculative-snapshot-from-report
  [snapshot report child-effects child-diagnostics]
  (let [{:keys [runtime basis api]} snapshot
        db-before (:db (backend/state (:adapter basis)))
        _
        (when-not (identical? db-before (:db-before report))
          (throw
           (ex-info
            "Backend native-with changed the selected db-before identity."
            {:type :eacl/backend-contract-violation
             :eacl/error :eacl/backend-contract-violation
             :backend (:backend-id api)
             :operation :native-with
             :obligation :selected-db-before})))
        parent-speculative (:speculative basis)
        parent-effects
        (or (:effects parent-speculative) (empty-speculative-effects))
        effects (union-speculative-effects parent-effects child-effects)
        options (runtime-options runtime)
        adapter
        ((:basis-adapter api)
         (:db-after report)
         (select-keys options (:basis-adapter-config-keys api)))
        parent-identity (:identity basis)
        committed-root
        (or (:committed-root parent-speculative) parent-identity)
        root-schema-generation
        (if parent-speculative
          (:root-schema-generation parent-speculative)
          (backend/invoke (:adapter basis) :schema-generation))
        speculative-id (str (random-uuid))
        identity
        (assoc
         (adapter-semantic-identity
          adapter
          (select-keys parent-identity [:source-id :branch])
          (:source-lifecycle parent-identity))
         :speculative-id speculative-id)
        speculative
        {:id speculative-id
         :committed-root committed-root
         :root-schema-generation root-schema-generation
         :relation-coordinate-fn
         (get-in api [:impl :relation-coordinate])
         :effects effects
         :diagnostics
         (into (vec (:diagnostics parent-speculative)) child-diagnostics)}]
    (when-not (and (map? committed-root)
                   (or (nil? root-schema-generation)
                       (integer? root-schema-generation))
                   (fn? (:relation-coordinate-fn speculative))
                   (map? effects)
                   (vector? (:diagnostics speculative)))
      (throw
       (ex-info
        "Speculative snapshot provenance is incomplete."
        {:type :eacl/backend-contract-violation
         :eacl/error :eacl/backend-contract-violation
         :backend (:backend-id api)
         :operation :speculative-snapshot-construction})))
    (->Snapshot
     runtime
     (make-basis
      {:adapter adapter
       :selected-snapshot nil
       :semantic-identity identity
       :selection {:descriptor {:mode :minimize-latency}
                   :speculative? true}
       :execution-constraints (:execution-constraints basis)
       :maximum-snapshot-retention-ms (:maximum-retention-ms basis)
       :historical-basis? false
       :source-incarnation (:source-incarnation basis)
       :evaluation-time-ms (:evaluation-time-ms basis)
       :speculative speculative})
     api)))

(defn speculative-with-snapshot
  [snapshot tx-data]
  (when-not (sequential? tx-data)
    (invalid-public-request!
     :with ":tx-data must be a sequential collection."
     {:reason :invalid-request-shape
      :position :tx-data
      :value tx-data}))
  (let [{:keys [basis api]} snapshot
        _ (basis-open! basis)
        native-with (:native-with api)]
    (when-not (fn? native-with)
      (speculative-capability! api :native-with))
    (let [db-before (:db (backend/state (:adapter basis)))
          report
          (validate-native-with-report!
           api (native-with db-before (vec tx-data)))
          child-effects (emitted-effects api report)]
      (speculative-snapshot-from-report
       snapshot report child-effects []))))

(defn speculative-with-schema-snapshot
  [snapshot schema options]
  (validate-closed-request!
   :with-schema options #{} #{:orphan-policy})
  (let [{:keys [runtime basis api]} snapshot
        _ (basis-open! basis)
        native-with (:native-with api)
        plan-replacement (get-in api [:schema :plan-replacement])]
    (when-not (fn? native-with)
      (speculative-capability! api :native-with))
    (when-not (ifn? plan-replacement)
      (speculative-capability! api :with-schema))
    (let [db-before (:db (backend/state (:adapter basis)))
          plan
          (plan-replacement
           db-before schema
           (merge
            (select-keys (runtime-options runtime) [:expression-limits])
            (or options {})
            (qualified-schema-options api db-before schema (runtime-options runtime))))
          tx-data (:speculative-tx-data plan)
          _
          (when-not (and (map? plan)
                         (sequential? tx-data)
                         (set? (:changed-schema-components plan))
                         (set? (:affected-relationships plan))
                         (set? (:removed-relations plan))
                         (vector? (:diagnostics plan))
                         (boolean? (:no-op? plan)))
            (throw
             (ex-info
              "Backend schema planner returned an incomplete speculative plan."
              {:type :eacl/backend-contract-violation
               :eacl/error :eacl/backend-contract-violation
               :backend (:backend-id api)
               :operation :plan-schema-replacement})))
          report
          (validate-native-with-report!
           api (native-with db-before (vec tx-data)))
          effects
          {:complete? true
           :relationships (:affected-relationships plan)
           :schema-components (:changed-schema-components plan)
           :other #{}}]
      (speculative-snapshot-from-report
       snapshot report effects (:diagnostics plan)))))

(defn- snapshot-tx-ordinary-relationships
  [snapshot updates app-datoms]
  (let [{:keys [basis api runtime]} snapshot
        _ (basis-open! basis)
        db (:db (backend/state (:adapter basis)))
        plan-update (get-in api [:impl :tx-update-relationship])
        prepare (or (:prepare-relationship-tx api)
                    (fn [_db tx] (relationship-commit-preconditions-first tx)))]
    (when-not (ifn? plan-update) (speculative-capability! api :tx-relationship))
    (let [schema ((get-in api [:schema :read-schema]) db)
          options (runtime-options runtime)
          _ (doseq [{:keys [relationship]} updates]
              (validate-relationship-write-schema! schema relationship))
          internal-updates
          (relationship-mutations/coalesce-updates
           (mapv (fn [update]
                   (update-in update [:relationship] #(spice-relationship->internal db options %))) updates))
          raw (into (vec (distinct (mapcat #(plan-update db %) internal-updates))) app-datoms)]
      (if (seq raw) (vec (prepare db raw)) []))))

(defn snapshot-tx-relationships
  [snapshot request]
  (validate-update-request! :tx-relationships request)
  (let [{:keys [updates tx-data] :or {tx-data []}} request
        {:keys [basis api runtime]} snapshot
        _ (basis-open! basis)
        updates (relationship-mutations/normalize-public-updates (vec updates))
        app-datoms (qualified-writes/application-datoms tx-data #{})]
    (if *qualified-authorization-enabled?*
      (let [plan (or (:qualified-plan api)
                     (typed-capability-error! :qualified-relationship-publication (:backend-id api)))
            db (:db (backend/state (:adapter basis)))
            entries (qualified-publication-entries
                     api {:db db :adapter (:adapter basis) :basis-identity (:identity basis)}
                     (runtime-options runtime) updates)
            entries (mapv (fn [entry]
                            (if (contains? entry :prepared-qualifier)
                              (let [prepared (:prepared-qualifier entry)]
                                (when-not (or (nil? prepared) (qualified-writes/prepared? prepared))
                                  (qualified-writes/error! :prepared-qualifier-required))
                                (assoc entry :value prepared :expected-value (:value entry)))
                              entry)) entries)]
        (:tx-data (plan db entries app-datoms
                        (select-keys (:identity basis) [:source-id :branch]))))
      (do
        (when (some #(or (contains? % :prepared-qualifier)
                         (seq (select-keys (:relationship %) relationship-mutations/qualifier-keys))) updates)
          (typed-capability-error! :qualified-relationship-publication (:backend-id api)))
        (snapshot-tx-ordinary-relationships snapshot updates app-datoms)))))

(defn snapshot-tx-relationship
  [snapshot update]
  (snapshot-tx-relationships
   snapshot {:updates [(if (contains? update :relationship)
                         update
                         (cond-> {:operation (:operation update)
                                  :relationship (dissoc update :operation :prepared-qualifier)}
                           (contains? update :prepared-qualifier)
                           (assoc :prepared-qualifier (:prepared-qualifier update))))]}))

(defn- with-page-lookahead
  "Runs the client-level page operation `thunk` and, when the client has
  lookahead configured, submits the served page's continuation through the
  same public operation on `client` after the response is complete."
  [client runtime operation request thunk]
  (let [page (thunk)
        options (runtime-options runtime)
        qualified? *qualified-authorization-enabled?*]
    (when-let [state (:lookahead-state options)]
      (lookahead/submit!
       state operation request page
       (fn [continuation]
         (binding [*qualified-authorization-enabled?* qualified?]
           (case operation
             :lookup-resources (eacl/lookup-resources client continuation)
             :lookup-subjects (eacl/lookup-subjects client continuation)
             :read-relationships (eacl/read-relationships client continuation))))
       (:io-observer options)))
    page))

(defn- call-with-transient-snapshot
  "Selects one request basis, delegates to the ordinary Snapshot reader, and
  releases in `finally`. The transient runtime carries only the already
  normalized request contract; it still contains no source or writer."
  [runtime source api operation request f]
  (let [opts (ensure-execution-contract
              (runtime-options runtime) operation request)
        selected (select-request-basis
                  api source opts (:consistency request))
        selected-options (:runtime-options selected)
        prepared-options
        (-> selected-options
            ;; A retained snapshot owns its immutable captured lifecycle. It
            ;; must not retain a live path to later client cache/source
            ;; incarnations through the mutable outer state atom.
            (dissoc :runtime-lifecycle-state)
            (assoc ::transient-acl-selection? true
                   :execution-contract (:execution-contract opts)
                   ::captured-runtime-cache-lifecycle
                   (:runtime-cache-lifecycle selected-options)))
        transient-runtime
        (map->Runtime {prepared-runtime-options-key prepared-options})
        snapshot (->Snapshot transient-runtime
                             (make-basis selected)
                             (reader-api api))]
    (try
      (binding [relay/*acl-cursor-recovery-source* source]
        (f snapshot))
      (finally
        (eacl/release! snapshot)))))

(defrecord Acl [runtime source writer api]
  IAuthorizationReader
  (-check-permission [_ request]
    (eacl/validate-reader-request! :check-permission request)
    (call-with-transient-snapshot
     runtime source api :check-permission request
     #(eacl/-check-permission % request)))
  (-read-schema [_ request]
    (eacl/validate-reader-request! :read-schema request)
    (call-with-transient-snapshot
     runtime source api :read-schema request
     #(eacl/-read-schema % request)))
  (-read-relationships [this request]
    (eacl/validate-reader-request! :read-relationships request)
    (relationship-filters/validate! request)
    (authorization-filters/validate-scan-authorization! request)
    (with-page-lookahead
      this runtime :read-relationships request
      #(binding [relationship-filters/*validated-request?* true
                 authorization-filters/*validated-request?* true]
         (call-with-transient-snapshot
          runtime source api :read-relationships request
          (fn [snapshot] (eacl/-read-relationships snapshot request))))))
  (-lookup-resources [this request]
    (eacl/validate-reader-request! :lookup-resources request)
    (validate-lookup-request! (runtime-options runtime) :lookup-resources request)
    (with-page-lookahead
      this runtime :lookup-resources request
      #(binding [authorization-filters/*validated-request?* true]
         (call-with-transient-snapshot
          runtime source api :lookup-resources request
          (fn [snapshot] (eacl/-lookup-resources snapshot request))))))
  (-lookup-subjects [this request]
    (eacl/validate-reader-request! :lookup-subjects request)
    (validate-lookup-request! (runtime-options runtime) :lookup-subjects request)
    (with-page-lookahead
      this runtime :lookup-subjects request
      #(binding [authorization-filters/*validated-request?* true]
         (call-with-transient-snapshot
          runtime source api :lookup-subjects request
          (fn [snapshot] (eacl/-lookup-subjects snapshot request))))))
  (-count-resources [_ request]
    (eacl/validate-reader-request! :count-resources request)
    (call-with-transient-snapshot
     runtime source api :count-resources request
     #(eacl/-count-resources % request)))
  (-count-subjects [_ request]
    (eacl/validate-reader-request! :count-subjects request)
    (call-with-transient-snapshot
     runtime source api :count-subjects request
     #(eacl/-count-subjects % request)))
  (-expand-permission-tree [_ request]
    (eacl/validate-reader-request! :expand-permission-tree request)
    (permission-tree/validate-request! request)
    (call-with-transient-snapshot
     runtime source api :expand-permission-tree request
     #(eacl/-expand-permission-tree % request)))

  IBatchedAuthorization
  (-check-permissions [_ request]
    (let [request
          (batch/validate-request!
           request (:aggregate-limits (runtime-options runtime)))
          _ (request-cache-controls request)]
      (if (empty? (:checks request))
        (do
          (caveat-context/prepare (get request :caveat-context {}))
          (execution/normalize
           (runtime-options runtime) :check-permissions request)
          [])
        (batch/call-with-demand-error
         0 batch/empty-aggregate-counters
         #(call-with-transient-snapshot
           runtime source api :check-permissions request
           (fn [snapshot]
             (eacl/-check-permissions snapshot request)))))))

  ISnapshotSource
  (-snapshot [_ consistency-value options]
    (validate-public-snapshot-options! options)
    (let [opts
          (ensure-execution-contract
           (merge (runtime-options runtime) options)
           :snapshot
           {:consistency consistency-value})
          selected
          (select-request-basis api source opts consistency-value)
          ;; Selection returns the already attached immutable lifecycle that
          ;; belongs to this retained basis. Store that normalized map once;
          ;; per-read contracts are intentionally removed and normalized from
          ;; each public request as before.
          prepared-options
          (dissoc (:runtime-options selected) :execution-contract)
          snapshot-runtime
          (map->Runtime {prepared-runtime-options-key prepared-options})]
      (->Snapshot
       snapshot-runtime
       (make-basis selected)
       (reader-api api))))

  ISpeculativeAuthorization
  (-with [this tx-data]
    (let [parent (eacl/snapshot this)]
      (try
        (eacl/-with parent tx-data)
        (finally
          (eacl/release! parent)))))
  (-with-schema [this schema options]
    (let [parent (eacl/snapshot this)]
      (try
        (eacl/-with-schema parent schema options)
        (finally
          (eacl/release! parent)))))
  (-tx-relationship [_ _update]
    (typed-capability-error! :tx-relationship :acl))
  (-speculative-diagnostics [_]
    (typed-capability-error! :speculative-diagnostics :acl))

  IRelationshipPreparation
  (-prepare-relationship! [_ relationship]
    (writer-prepare-relationship! (writable! writer) relationship))
  (-discard-prepared-relationship! [_ prepared]
    (writer-discard-prepared-relationship! (writable! writer) prepared))

  IAuthorizationWriter
  (-write-schema! [_ request]
    (write-schema-through! (writable! writer) request))
  (-write-relationships! [_ request]
    (writer-write-relationships! (writable! writer) request))
  (-delete-object! [_ {:keys [object native-eid] :as request}]
    (validate-delete-object-request! request)
    (when (and (contains? request :native-eid)
               (not (and (integer? native-eid) (pos? native-eid))))
      (throw
       (ex-info
        "A native entity ID must be a positive integer."
        {:type :eacl/invalid-object-id
         :eacl/error :eacl/invalid-object-id
         :native-eid native-eid})))
    (writer-delete-object! (writable! writer) request)))

(defn client?
  "True when `client` is a shared-orchestration client for `backend-id`."
  [client backend-id]
  (and (instance? Acl client)
       (= backend-id (get-in client [:api :backend-id]))))

(defn- unsupported-database-value!
  [backend-id basis-kind data cause]
  (throw
   (ex-info
    "Database value is not an admissible public authorization basis."
    (merge
     {:type :eacl/unsupported-database-value
      :eacl/error :eacl/unsupported-database-value
      :backend backend-id
      :basis-kind basis-kind}
     data)
    cause)))

(defn snapshot-db
  "Returns the native immutable value held by a backend-specific snapshot."
  [snapshot backend-id]
  (when-not (and (instance? Snapshot snapshot)
                 (= backend-id (get-in snapshot [:api :backend-id])))
    (unsupported-database-value!
     backend-id :foreign-backend {:target :snapshot} nil))
  (basis-open! (:basis snapshot))
  (:db (backend/state (get-in snapshot [:basis :adapter]))))

(defn- client-options
  [client]
  (if (instance? Acl client)
    (runtime-options (:runtime client))
    {}))

(defn- runtime-cache-lifecycle-config
  [runtime]
  (::runtime-cache-lifecycle-config runtime))

(defn- rotate-runtime-cache-lifecycle!
  [runtime make-next]
  (let [state (:runtime-lifecycle-state runtime)]
    (when-not state
      (throw
       (ex-info
        "EACL client has no runtime cache lifecycle."
        {:type :eacl/invalid-client
         :eacl/error :eacl/invalid-client})))
    (loop []
      (let [current @state
            next (make-next current)]
        (if (compare-and-set! state current next)
          {:installed next :detached current}
          (recur))))))

(defn- install-restored-runtime-cache-lifecycle!
  [runtime captured candidate]
  (let [state (:runtime-lifecycle-state runtime)
        captured-source-lifecycle (:source-lifecycle captured)
        captured-source-incarnation (:source-incarnation captured)]
    (loop [current captured]
      (when-not (and (= captured-source-lifecycle
                        (:source-lifecycle current))
                     (identical? captured-source-incarnation
                                 (:source-incarnation current)))
        (throw
         (ex-info
          "Cache restore raced a source-lifecycle rotation."
          {:type :eacl/cache-restore-lifecycle-conflict
           :eacl/error :eacl/cache-restore-lifecycle-conflict
           :captured-source-lifecycle captured-source-lifecycle
           :current-source-lifecycle (:source-lifecycle current)})))
      ;; The candidate's stores and values were validated exactly once. A
      ;; same-lineage CAS loss may only rebase its process-local revision;
      ;; it never reconstructs or revalidates snapshot entries.
      (let [candidate
            (assoc candidate
                   :content-revision
                   (inc (lifecycle-content-revision current)))]
        (if (compare-and-set! state current candidate)
          {:installed candidate :detached current}
          (recur @state))))))

(defn expire-cache!
  "Rotates the complete local cache/token lifecycle for one EACL client.

  The optional second argument is the coordinated lifecycle identity to use
  across processes after a restore. Without it, a fresh process-local UUID is
  installed. In-flight requests retain their captured old lifecycle."
  ([client]
   (expire-cache! client (uuid/fresh)))
  ([client source-lifecycle]
   (let [source-lifecycle (causal-token/validate-source-lifecycle! source-lifecycle)
         runtime (:runtime client)
         config (runtime-cache-lifecycle-config runtime)
         rotation
         (rotate-runtime-cache-lifecycle!
          runtime
          (fn [current]
            (when (and (= uuid/initial source-lifecycle)
                       (not= source-lifecycle (:source-lifecycle current)))
              (throw (ex-info "A replaced source cannot return to the initial lifecycle."
                              {:type :eacl/invalid-source-lifecycle
                               :eacl/error :eacl/invalid-source-lifecycle
                               :reason :retired-initial-source-lifecycle})))
            (fresh-runtime-cache-lifecycle
             config
             source-lifecycle
             (inc (lifecycle-content-revision current)))))]
     (accumulate-detached-cache-counters!
      runtime (:detached rotation))
     (record-runtime-cache-expiration!
      runtime (:detached rotation)))
   nil))

(defn clear-answer-cache!
  "Evicts authorization answers, exact denotations, and resumable page state.

  Unlike `expire-cache!`, this is not a source-lifecycle rotation: it retains
  the client's derived schema artifacts, sealed plans, signing
  keys, and cursor codec artifacts. It is therefore suitable for operational
  answer-cache testing and capacity management, but MUST NOT be used after a
  restore, history replacement, or unsupported authorization mutation."
  [client]
  (let [runtime (:runtime client)
        config (runtime-cache-lifecycle-config runtime)
        rotation
        (rotate-runtime-cache-lifecycle!
         runtime
         (fn [current]
           (narrow-runtime-cache-lifecycle
            config current (inc (lifecycle-content-revision current)))))]
    (accumulate-detached-cache-counters!
     runtime (:detached rotation))
    (record-runtime-cache-expiration!
     runtime (:detached rotation)))
  nil)

(defn cache-stats
  "Returns private completed-cache counters for one EACL client."
  [client]
  (let [opts (client-options client)
        basis-store (:basis-cache-store opts)
        continuation-store (:continuation-cache-store opts)
        structural-stats
        (some-> (:derived-schema-caches opts) derived-schema/stats)]
    (cond->
     (assoc (merge-cache-counters
             (if basis-store
               (cache/basis-cache-stats basis-store)
               {:disabled? true})
             (or (some-> (::runtime-cache-lifecycle-metrics
                          (:runtime client))
                         deref)
                 {}))
            :structural-metrics
            (or structural-stats {:entry-count 0 :max-entries 0}))
      continuation-store
      (assoc :continuations
             (continuation/stats continuation-store))
      (:scan-tier opts)
      (assoc :scan-cache (scan-cache/stats (:scan-tier opts)))
      (:range-tier opts)
      (assoc :range-reuse (range-reuse/stats (:range-tier opts))))))

(defn- require-cache-client-options!
  [client operation]
  (when-not (instance? Acl client)
    (throw
     (ex-info (str operation " requires an EACL client.")
              {:type :eacl/invalid-client
               :eacl/error :eacl/invalid-client})))
  (assoc (client-options client) :source (:source client)))

(defn export-cache-snapshot
  "Exports a count-bounded process-neutral authorization-cache v3 value.

  The host MUST authenticate and encoded-size-bound any externally persisted
  representation. Continuations, cursors, metrics, backend snapshots, and
  process-local identity tokens are excluded."
  [client bounds]
  (let [opts (require-cache-client-options! client "export-cache-snapshot")]
    (if-let [store (:basis-cache-store opts)]
      (cache/export-basis-snapshot store bounds)
      {:type :eacl/cache-disabled
       :eacl/error :eacl/cache-disabled
       :disabled? true
       :entry-count 0})))

(defn- restore-cache-with!
  "Atomically restores an already authenticated and decoded cache snapshot.

  External bytes MUST be authenticated and encoded-size-bound before decoding
  because this function's first argument is a trusted immutable value. Restore
  never selects a backend basis or alters source freshness."
  [client restore!]
  (let [opts (require-cache-client-options! client "restore-cache-snapshot!")
        runtime (:runtime client)]
    (if (:basis-cache-store opts)
      (let [state (:runtime-lifecycle-state runtime)
            captured @state
            config (runtime-cache-lifecycle-config runtime)
            candidate
            (fresh-runtime-cache-lifecycle
             config
             (:source-lifecycle captured)
             (lifecycle-content-revision captured))
            result
            (restore! (:basis-cache-store candidate)
                      (assoc opts :source-lifecycle (:source-lifecycle captured)))]
        (when (:restored? result)
          (let [installation
                (install-restored-runtime-cache-lifecycle!
                 runtime captured candidate)]
            (accumulate-detached-cache-counters!
             runtime (:detached installation))))
        result)
      {:type :eacl/cache-disabled
       :eacl/error :eacl/cache-disabled
       :disabled? true
       :restored? false})))

(defn- cache-restore-lineage [opts]
  {:source-scope (assoc (source/source-scope (:source opts))
                        :backend (source/backend-id (:source opts)))
   :source-lifecycle (:source-lifecycle opts)})

(defn restore-cache-snapshot!
  "Restores an already authenticated and decoded trusted cache value."
  [client snapshot bounds]
  (restore-cache-with!
   client (fn [store opts]
            (cache/restore-basis-snapshot! store snapshot bounds (cache-restore-lineage opts)))))

(defn export-authenticated-cache-snapshot
  "Exports bounded, authenticated optional cache bytes under the primary ring."
  [client bounds]
  (let [opts (require-cache-client-options! client "export-authenticated-cache-snapshot")]
    (if-let [store (:basis-cache-store opts)]
      (cache/export-authenticated-basis-snapshot store bounds (:format-options opts))
      {:disabled? true :entry-count 0})))

(defn restore-authenticated-cache-snapshot!
  "Restores optional cache bytes; retired keys miss without changing local caches."
  [client token bounds]
  (restore-cache-with!
   client (fn [store opts]
            (cache/restore-authenticated-basis-snapshot! store token bounds (:format-options opts)
                                                         (cache-restore-lineage opts)))))

(defn cache-content-revision
  "Returns a conservative process-local dirty revision for authorization content.

  It advances for mapping publication or eviction and for explicit clear,
  expiry, or restore, but not for database writes, lookup-only metrics, or LRU
  touches. It may advance for a process-local managed-to-exact promotion that
  portable export omits. Values are not comparable across processes."
  [client]
  (let [opts (require-cache-client-options! client "cache-content-revision")
        lifecycle (:runtime-cache-lifecycle opts)]
    (if (:basis-cache-store opts)
      (lifecycle-content-revision lifecycle)
      {:type :eacl/cache-disabled
       :eacl/error :eacl/cache-disabled
       :disabled? true})))

(defn refresh-metrics!
  "Drops currently resident derived schema/plan artifacts without backend mutation.

  This is a point-in-time retention reset, not a quiescence barrier: a
  concurrent request that already captured the same validated store may
  publish an artifact immediately afterward. Returned statistics are a
  contemporaneous snapshot, and this timing never affects authorization.

  `:eager? true` immediately rereads and validates the bounded permission
  schema, repopulating structural artifacts for the current generation."
  ([client] (refresh-metrics! client {}))
  ([client {:keys [eager?]
            :or {eager? false} :as opts}]
   (when-not (instance? Acl client)
     (typed-capability-error! :metrics :non-eacl))
   (when-let [unknown
              (seq (remove #{:eager?} (keys opts)))]
     (throw (ex-info "Unknown metric refresh option."
                     {:type :eacl/invalid-config
                      :eacl/error :eacl/invalid-config
                      :unknown-keys (vec unknown)})))
   (when-not (boolean? eager?)
     (throw (ex-info "Metric refresh :eager? option must be boolean."
                     {:type :eacl/invalid-config
                      :eacl/error :eacl/invalid-config
                      :key :eager?
                      :value eager?})))
   (let [store (:derived-schema-caches (client-options client))]
     (some-> store derived-schema/clear!)
     (when eager?
       (eacl/read-schema client {}))
     {:structural-refreshed? true
      :structural-metrics
      (or (some-> store derived-schema/stats)
          {:entry-count 0 :max-entries 0})})))

(def base-client-opt-keys
  "The uniform make-client option surface shared by every backend
  (backend-unification, D-7). Per-backend extensions are declared via the
  api's :extra-client-opt-keys and documented on the backend's make-client."
  #{:entid->object-id
    :clock
    :caveat-evaluator
    :qualifier-cache
    :object-id->lookup-ref
    :internal-cursor->spice
    :spice-cursor->internal
    :cursor-ttl-seconds
    :cache
    :proof-contract-reporter
    :recursive-traversal-limits
    :expression-limits
    :permission-tree-limits
    :security-key
    :security-keyring
    :security-kid
    :security-keyring-controller
    :zed-token-key
    :zed-token-keyring
    :zed-token-kid
    :zed-token-keyring-controller
    :token-ttl-seconds
    :source-lifecycle
    :adapter-fingerprint
    :adapter-deterministic?
    :identity-immutable?
    :consistency-sync-timeout-ms
    :execution-timeout-ms
    :aggregate-limits
    :service-admission
    :read-only?
    :scan-cache
    :range-reuse
    :lookahead
    :io-observer})

(defn make-client
  "Builds the shared authorization acl over one backend api map.

  Validates the uniform option surface, assembles the client-private caches,
  and returns an Acl. Managed reuse is automatic when the
  selected immutable snapshot supplies a complete native-generation proof.
  Backend make-client wrappers supply `api` and document their
  :extra-client-opt-keys."
  [api conn
   {:as   config-opts
    :keys [entid->object-id
           object-id->lookup-ref
           internal-cursor->spice
           spice-cursor->internal
           cursor-ttl-seconds
           cache
           proof-contract-reporter
           recursive-traversal-limits
           expression-limits
           permission-tree-limits
           token-ttl-seconds
           source-lifecycle
           adapter-fingerprint
           adapter-deterministic?
           identity-immutable?
           consistency-sync-timeout-ms
           execution-timeout-ms
           aggregate-limits
           service-admission
           read-only?]
    :or   {object-id->lookup-ref  (fn [obj-id] [:eacl/id obj-id])
           internal-cursor->spice default-internal-cursor->spice
           spice-cursor->internal default-spice-cursor->internal}}]
  (let [known-client-opt-keys
        (into base-client-opt-keys (:extra-client-opt-keys api))]
    (when-let [unknown-keys (seq (remove known-client-opt-keys (keys config-opts)))]
      (throw (ex-info (str "EACL Config Error: unknown make-client option(s) " (pr-str (vec unknown-keys))
                           ". Known options: " (pr-str (vec (sort known-client-opt-keys))) ".")
                      {:type :eacl/invalid-config :eacl/error :eacl/invalid-config
                       :unknown-keys (vec unknown-keys)
                       :known-keys known-client-opt-keys}))))
  (when (and (contains? config-opts :io-observer)
             (some? (:io-observer config-opts))
             (not (fn? (:io-observer config-opts))))
    (throw (ex-info "EACL Config Error: :io-observer must be a function."
                    {:type :eacl/invalid-config :eacl/error :eacl/invalid-config
                     :key :io-observer
                     :value (:io-observer config-opts)})))
  (when (and (contains? config-opts :clock) (not (fn? (:clock config-opts))))
    (throw (ex-info "EACL Config Error: :clock must be a zero-argument millisecond clock function."
                    {:type :eacl/invalid-config :eacl/error :eacl/invalid-config :key :clock})))
  (lookahead/validate-option! (:lookahead config-opts))
  (when (some? (:caveat-evaluator config-opts))
    (caveat-evaluator/require-matching!
     (:caveat-evaluator config-opts) caveat-evaluator/profile-fingerprint))
  (qualifier-cache/normalize-option (:qualifier-cache config-opts))
  (when-let [scan-cache-option (:scan-cache config-opts)]
    (when-not (or (false? scan-cache-option)
                  (and (map? scan-cache-option)
                       (every? #{:max-entries :max-prefix}
                               (keys scan-cache-option))
                       (every? (fn [[_ value]] (pos-int? value))
                               scan-cache-option)))
      (throw (ex-info (str "EACL Config Error: :scan-cache must be false or a "
                           "map of positive integers under :max-entries and "
                           ":max-prefix.")
                      {:type :eacl/invalid-config
                       :eacl/error :eacl/invalid-config
                       :key :scan-cache
                       :value scan-cache-option}))))
  (when-let [range-option (:range-reuse config-opts)]
    (when-not (or (false? range-option)
                  (and (map? range-option)
                       (every? #{:max-entries :max-results-per-walk
                                 :max-segments-per-walk}
                               (keys range-option))
                       (every? (fn [[_ value]] (pos-int? value))
                               range-option)))
      (throw (ex-info (str "EACL Config Error: :range-reuse must be false or a "
                           "map of positive integers under :max-entries, "
                           ":max-results-per-walk, and :max-segments-per-walk.")
                      {:type :eacl/invalid-config
                       :eacl/error :eacl/invalid-config
                       :key :range-reuse
                       :value range-option}))))
  (when (and (contains? config-opts :adapter-deterministic?)
             (not (boolean? adapter-deterministic?)))
    (throw (ex-info "EACL Config Error: :adapter-deterministic? must be boolean."
                    {:type :eacl/invalid-config :eacl/error :eacl/invalid-config
                     :key :adapter-deterministic?
                     :value adapter-deterministic?})))
  (when (and (contains? config-opts :identity-immutable?)
             (not (boolean? identity-immutable?)))
    (throw
     (ex-info
      "EACL Config Error: :identity-immutable? must be boolean."
      {:type :eacl/invalid-config :eacl/error :eacl/invalid-config
       :key :identity-immutable?
       :value identity-immutable?})))
  (when-not (or (nil? proof-contract-reporter)
                (fn? proof-contract-reporter))
    (throw
     (ex-info "EACL Config Error: :proof-contract-reporter must be a function."
              {:type :eacl/invalid-config
               :eacl/error :eacl/invalid-config
               :key :proof-contract-reporter
               :value proof-contract-reporter})))
  (when adapter-fingerprint
    (try
      (secure/encode-canonical adapter-fingerprint)
      (catch #?(:clj Exception :cljs :default) error
        (throw (ex-info "EACL Config Error: :adapter-fingerprint must be portable canonical data."
                        {:type :eacl/invalid-config :eacl/error :eacl/invalid-config
                         :key :adapter-fingerprint}
                        error)))))
  (when (and (contains? config-opts :token-ttl-seconds)
             (not (and (integer? token-ttl-seconds)
                       (pos? token-ttl-seconds))))
    (throw (ex-info "EACL Config Error: :token-ttl-seconds must be positive."
                    {:type :eacl/invalid-config :eacl/error :eacl/invalid-config
                     :key :token-ttl-seconds
                     :value token-ttl-seconds})))
  (when (and (contains? config-opts :cursor-ttl-seconds)
             (not (and (integer? cursor-ttl-seconds)
                       (pos? cursor-ttl-seconds)
                       (<= cursor-ttl-seconds
                           backend/maximum-exact-integer))))
    (throw
     (ex-info
      "EACL Config Error: :cursor-ttl-seconds must be a positive portable exact integer."
      {:type :eacl/invalid-config
       :eacl/error :eacl/invalid-config
       :key :cursor-ttl-seconds
       :value cursor-ttl-seconds
       :maximum backend/maximum-exact-integer})))
  (when (and (contains? config-opts :consistency-sync-timeout-ms)
             (not (and (integer? consistency-sync-timeout-ms)
                       (pos? consistency-sync-timeout-ms))))
    (throw (ex-info "EACL Config Error: :consistency-sync-timeout-ms must be positive."
                    {:type :eacl/invalid-config :eacl/error :eacl/invalid-config
                     :key :consistency-sync-timeout-ms
                     :value consistency-sync-timeout-ms})))
  (when (and (contains? config-opts :execution-timeout-ms)
             (not (and (integer? execution-timeout-ms)
                       (pos? execution-timeout-ms)
                       (<= execution-timeout-ms
                           execution/maximum-execution-timeout-ms))))
    (throw
     (ex-info
      "EACL Config Error: :execution-timeout-ms must be a positive integer within the supported range."
      {:type :eacl/invalid-config :eacl/error :eacl/invalid-config
       :key :execution-timeout-ms
       :value execution-timeout-ms
       :maximum-timeout-ms execution/maximum-execution-timeout-ms})))
  (when-not (or (nil? read-only?) (boolean? read-only?))
    (throw
     (ex-info
      "EACL Config Error: :read-only? must be boolean."
      {:type :eacl/invalid-config
       :eacl/error :eacl/invalid-config
       :key :read-only?
       :value read-only?})))
  (let [source-lifecycle
        (if (contains? config-opts :source-lifecycle)
          (try
            (causal-token/validate-source-lifecycle! source-lifecycle)
            (catch #?(:clj Exception :cljs :default) error
              (throw
               (ex-info "EACL Config Error: :source-lifecycle requires a native UUID."
                        {:type :eacl/invalid-config :eacl/error :eacl/invalid-config
                         :key :source-lifecycle :expected :uuid
                         :reason (:type (ex-data error))}
                        error))))
          uuid/initial)
        codec-instance-id (str (random-uuid))
        prepared-native-source-id-key
        (:prepared-native-source-id-key api)
        native-source-id
        (if (and prepared-native-source-id-key
                 (contains? config-opts prepared-native-source-id-key))
          (get config-opts prepared-native-source-id-key)
          (if-let [native-source-id-fn (:native-source-id api)]
            (native-source-id-fn conn)
            (str (random-uuid))))
        {:keys [format-options zed-token-format-options]}
        (security-config/format-scopes config-opts)
        zed-token-format-options
        (assoc zed-token-format-options :token-ttl-seconds
               (or token-ttl-seconds causal-token/default-token-ttl-seconds))
        wildcard-entid (fn [db] ((:entid api) db wildcard/lookup-ref))
        ;; `*` names the one EACL-owned wildcard subject entity, whatever the
        ;; application codec; no concrete ID may resolve to that entity.
        object-id->entid (fn [db object-id]
                           (if (= wildcard/object-id object-id)
                             (wildcard-entid db)
                             (let [lookup-ref (object-id->lookup-ref object-id)]
                               ;; EACL's own control entities (schema,
                               ;; relations, permission expressions,
                               ;; metadata) share :eacl/id with application
                               ;; objects but are never public objects.
                               (when-not (and (vector? lookup-ref)
                                              (= :eacl/id (first lookup-ref))
                                              (safe-retraction/control-entity-id?
                                               (second lookup-ref)))
                                 (let [eid ((:entid api) db lookup-ref)]
                                   (if (and (some? eid)
                                            (or (not (vector? lookup-ref))
                                                (not= :eacl/id (first lookup-ref))
                                                (= wildcard/lookup-ref lookup-ref))
                                            (= eid (wildcard-entid db)))
                                     nil
                                     eid))))))
        custom-codec?
        (boolean
         (or entid->object-id
             (contains? config-opts :object-id->lookup-ref)))
        managed-cache-eligible?
        (or (not custom-codec?)
            (and (some? adapter-fingerprint)
                 (true? adapter-deterministic?)))
        immutable-identity-contract?
        (if (contains? config-opts :identity-immutable?)
          (true? identity-immutable?)
          (not custom-codec?))
        proof-equivalent-cursors?
        (and managed-cache-eligible? immutable-identity-contract?)
        runtime-lifecycle-state
        (atom nil)
        runtime-cache-lifecycle-config
        {:cache-option cache
         :scan-cache-option (:scan-cache config-opts)
         :qualifier-cache-option (:qualifier-cache config-opts)
         :range-reuse-option (:range-reuse config-opts)
         :proof-contract-reporter proof-contract-reporter
         :derived-schema-store-factory derived-schema/store
         :runtime-lifecycle-state runtime-lifecycle-state}
        initial-runtime-cache-lifecycle
        (fresh-runtime-cache-lifecycle
         runtime-cache-lifecycle-config source-lifecycle 0)
        _
        (reset! runtime-lifecycle-state initial-runtime-cache-lifecycle)
        basis-cache-store
        (:basis-cache-store initial-runtime-cache-lifecycle)
        cursor-codec-cache
        (:cursor-codec-cache initial-runtime-cache-lifecycle)
        cursor-construction-cache
        (:cursor-construction-cache initial-runtime-cache-lifecycle)
        entid->object-id (let [custom-external-id? (some? entid->object-id)
                               external-id (or entid->object-id
                                               (:default-entid->object-id api))]
                           ;; The wildcard subject renders as `*`; a concrete
                           ;; object may not claim that reserved ID.
                           (fn [db eid]
                             ;; Application codecs need not accept EACL's
                             ;; private entity or preserve its reserved ID.
                             ;; The default codec already returns :eacl/id,
                             ;; so ordinary default identities need no probe.
                             (if (and custom-external-id? (some? eid)
                                      (= eid (wildcard-entid db)))
                               wildcard/object-id
                               (let [id (external-id db eid)]
                                 (cond
                                   (= wildcard/object-id id)
                                   (if (= eid (wildcard-entid db))
                                     wildcard/object-id
                                     (wildcard/reserved-object-id! eid))

                                   (and (= wildcard/entity-id id)
                                        (= eid (wildcard-entid db)))
                                   wildcard/object-id

                                   (some? id) id

                                   (and (some? eid) (= eid (wildcard-entid db)))
                                   wildcard/object-id

                                   :else nil)))))
        base-opts
        (merge
         (select-keys config-opts
                      (:extra-client-opt-keys api))
         {:object-id->lookup-ref object-id->lookup-ref
          :caveat-evaluator (if (contains? config-opts :caveat-evaluator)
                              (:caveat-evaluator config-opts)
                              (caveat-evaluator/default-evaluator))
          ::evaluation-clock (if (contains? config-opts :clock)
                               (authorization-clock/clock (:clock config-opts))
                               authorization-clock/system-clock)
          :io-observer (:io-observer config-opts)
          :lookahead-state
          (lookahead/state (lookahead/validate-option! (:lookahead config-opts)))
          :derived-schema-caches
          (:derived-schema-caches initial-runtime-cache-lifecycle)
          :adapter-fingerprint
          (or adapter-fingerprint
              {:backend (:backend-id api)
               :adapter-version backend/adapter-version
               :recursive-traversal-limits
               recursive-traversal-limits
               :codec
               (if custom-codec?
                 [:custom-unfingerprinted codec-instance-id]
                 (if immutable-identity-contract?
                   :eacl-id-immutable-v1
                   :eacl-id-current-v2))})
          :adapter-deterministic?
          (if custom-codec?
            (true? adapter-deterministic?)
            true)
          :identity-contract
          (if immutable-identity-contract?
            :selected-internal/immutable-external-injective-v3
            :selected-internal/current-external-injective-v2)
          :entid->object-id entid->object-id
          :object-id->entid object-id->entid
          :cursor-ttl-seconds cursor-ttl-seconds
          :format-options format-options
          :zed-token-format-options zed-token-format-options
          :source-lifecycle source-lifecycle
          :runtime-lifecycle-state runtime-lifecycle-state
          :native-source-id native-source-id
          :decision-kernel production-kernel/default-selection
          :consistency-sync-timeout-ms
          (or consistency-sync-timeout-ms 30000)
          :execution-timeout-ms
          (or execution-timeout-ms
              execution/default-execution-timeout-ms)
          :aggregate-limits
          (batch/normalize-client-limits aggregate-limits)
          :token-ttl-seconds
          (or token-ttl-seconds
              causal-token/default-token-ttl-seconds)
          :basis-cache-store
          basis-cache-store
          :proof-contract-reporter proof-contract-reporter
          :continuation-cache-store
          (:continuation-cache-store initial-runtime-cache-lifecycle)
          :cursor-codec-cache cursor-codec-cache
          :cursor-construction-cache cursor-construction-cache
          :managed-cache-enabled? managed-cache-eligible?
          :proof-equivalent-cursors? proof-equivalent-cursors?
          :recursive-traversal-limits
          (engine/normalize-recursive-traversal-limits
           recursive-traversal-limits)
          :expression-limits
          (expression-policy/normalize-client-limits expression-limits)
          :permission-tree-limits
          (permission-tree/normalize-limits
           permission-tree-limits)
          :object->entid (fn [db {:keys [id]}]
                           (object-id->entid db id))
          :internal-object->spice (fn [db {:keys [type id]}]
                                    (spice-object type (entid->object-id db id)))
          :spice-object->internal (fn [db obj]
                                    (update obj :id #(object-id->entid db %)))
          :internal-cursor->spice internal-cursor->spice
          :spice-cursor->internal spice-cursor->internal
                          ;; The service-edge bulkhead and replay ledger
                          ;; (bounded-physical-execution): nil leaves the
                          ;; routed engine unguarded, a map installs it.
          :service-admission
          (some-> (physical/normalize-service-admission
                   service-admission)
                  physical/make-service-admission)})
        adapter-constructor (:basis-adapter api)
        adapter-config-keys (:basis-adapter-config-keys api)
        _ (when-not (and (fn? adapter-constructor)
                         (set? adapter-config-keys))
            (throw
             (ex-info
              "Backend API must declare a basis-adapter constructor and closed configuration keys."
              {:type :eacl/invalid-backend-api
               :eacl/error :eacl/invalid-backend-api
               :backend (:backend-id api)
               :missing
               (cond
                 (not (fn? adapter-constructor)) :basis-adapter
                 :else :basis-adapter-config-keys)})))
        source-constructor (:source api)
        _ (when-not (fn? source-constructor)
            (throw
             (ex-info
              "Backend API must provide a basis-source constructor."
              {:type :eacl/invalid-backend-api
               :eacl/error :eacl/invalid-backend-api
               :backend (:backend-id api)
               :missing :source})))
        source (source-constructor conn base-opts)
        ;; Stable-engine qualification uses only long-lived source metadata;
        ;; client construction does not retain or own a request snapshot.
        _ (physical/require-qualified-source-topology! source)
        runtime
        (map->Runtime
         (assoc (select-keys base-opts runtime-option-keys)
                ::runtime-cache-lifecycle-config
                runtime-cache-lifecycle-config
                ::runtime-cache-lifecycle-metrics
                (atom {:expirations 0 :restores 0})))
        writer (when-not read-only?
                 (make-writer-role
                  api conn source
                  (assoc base-opts :source source)
                  runtime))]
    (->Acl runtime source writer api)))
