(ns com.yetanalytics.xapipe.client-test
  (:require [clojure.core.async :as a]
            [clojure.spec.alpha :as s]
            [clojure.string :as cs]
            [clojure.test :refer :all]
            [com.yetanalytics.xapipe.client :refer :all]
            [com.yetanalytics.xapipe.test-support :as sup]
            [io.pedestal.http :as http]
            [io.pedestal.http.route :as route])
  (:import [java.net ServerSocket]))

(sup/def-ns-check-tests
  com.yetanalytics.xapipe.client
  {;; Don't test stateful ones like this
   com.yetanalytics.xapipe.client/create-store ::sup/skip
   com.yetanalytics.xapipe.client/get-loop ::sup/skip
   com.yetanalytics.xapipe.client/shutdown ::sup/skip
   com.yetanalytics.xapipe.client/init-client ::sup/skip
   :default {sup/stc-opts {:num-tests 1}}})

(defn- free-port []
  (with-open [socket (ServerSocket. 0)]
    (.getLocalPort socket)))

(defn- flaky-target
  "A target that answers each POST to /xapi/statements with the next of
  `statuses`, then 200 once they run out. It keeps the body of each POST it
  answers with 200, and counts all POSTs."
  [port statuses]
  (let [remaining (atom statuses)
        posts     (atom 0)
        bodies    (atom [])
        handler   (fn [{:keys [body]}]
                    (swap! posts inc)
                    (let [[left _] (swap-vals! remaining rest)
                          status   (or (first left) 200)]
                      (if (= 200 status)
                        (do (swap! bodies conj (slurp body))
                            {:status 200
                             :headers {"Content-Type" "application/json"}
                             :body "[]"})
                        {:status status
                         :body ""})))
        server    (http/create-server
                   {::http/routes (route/expand-routes
                                   #{["/xapi/statements" :post handler
                                      :route-name ::post-statements]})
                    ::http/type   :jetty
                    ::http/host   "127.0.0.1"
                    ::http/port   port
                    ::http/join?  false})]
    {:start  #(http/start server)
     :stop   #(http/stop server)
     :posts  posts
     :bodies bodies}))

(defn- post!
  "POST statements to the target at port and wait for the result tuple."
  [port statements backoff-opts]
  (a/<!! (async-request
          (post-request {:url-base     (format "http://127.0.0.1:%d" port)
                         :xapi-prefix  "/xapi"
                         :xapi-version "1.0.3"}
                        statements
                        [])
          :backoff-opts backoff-opts)))

(defn- whole-batch?
  "Does a multipart body hold every statement and its closing boundary?"
  [body statements]
  (and (string? body)
       (every? #(cs/includes? body (get % "id")) statements)
       (cs/ends-with? (cs/trim body) "--")))

(deftest retried-post-delivers-whole-batch-test
  (let [statements (sup/gen-statements 10)]
    (doseq [status [503 502 504 429 420]]
      (testing (format "a POST that gets %d once, then 200" status)
        (let [port (free-port)
              {:keys [start stop posts bodies]} (flaky-target port [status])]
          (start)
          (try
            (let [[tag x] (post! port statements {:budget 100
                                                  :max-attempt 3})]
              (is (= :response tag) (str "Retry failed: " (ex-message x)))
              (is (= 2 @posts))
              (is (= 1 (count @bodies)))
              (is (whole-batch? (first @bodies) statements)))
            (finally
              (stop))))))))

(deftest retried-post-after-refused-connection-test
  (testing "a POST to a target that refuses connections until it starts"
    (let [statements (sup/gen-statements 10)
          port       (free-port)
          {:keys [start stop posts bodies]} (flaky-target port [])
          result     (a/thread
                       (post! port statements {:budget 4000
                                               :max-attempt 6}))]
      (Thread/sleep 300)
      (start)
      (try
        (let [[tag x] (a/<!! result)]
          (is (= :response tag) (str "Retry failed: " (ex-message x)))
          (is (= 1 @posts))
          (is (whole-batch? (first @bodies) statements)))
        (finally
          (stop))))))
