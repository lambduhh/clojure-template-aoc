(ns elf.input
  "Download your Advent of Code puzzle input into inputs/dayNN.txt.

  Runs under babashka (bb auth, bb get). Adapted from aoc-clj-elf by jjcomer,
  https://github.com/jjcomer/aoc-clj-elf/tree/b238e07 (Unlicense).

  Changes from upstream:
  - TLS certificates are verified. Upstream builds its HTTP client with
    `:ssl-context {:insecure true}`, which lets anyone on the network read the
    session cookie.
  - Only a 200 response is saved. Upstream writes any body, so an error page
    could be cached as your input and never re-fetched.
  - The file is written to a temp file and moved into place, so a failed
    download leaves nothing behind.
  - The session is read from a prompt or AOC_SESSION, not a command-line
    argument, so it stays out of shell history and process listings. The
    session file is git-ignored and readable only by its owner.
  - Inputs go to inputs/dayNN.txt, the layout aoc.input/slurp-day reads."
  (:require [babashka.cli :as cli]
            [babashka.fs :as fs]
            [babashka.http-client :as http]
            [clojure.edn :as edn]
            [clojure.string :as str])
  (:import (java.time ZoneId ZonedDateTime)))

(def session-file
  "Where `bb auth` stores session cookies, keyed by year. Git-ignored."
  "auth.edn")

(def inputs-dir "inputs")

;; Advent of Code unlocks each puzzle at midnight US Eastern.
(def aoc-zone (ZoneId/of "America/New_York"))

(defn- now [] (ZonedDateTime/now aoc-zone))

(defn current-year [] (.getYear (now)))

(defn today
  "Today's puzzle day, or nil outside December 1-25 (US Eastern)."
  []
  (let [t (now)]
    (when (and (= 12 (.getMonthValue t)) (<= 1 (.getDayOfMonth t) 25))
      (.getDayOfMonth t))))

;; ---------------------------------------------------------------- validation

(defn valid-year? [year]
  (and (int? year) (<= 2015 year (current-year))))

(defn valid-day? [day]
  (and (int? day) (<= 1 day 25)))

(defn valid-session?
  "True when `s` is a legal cookie value (RFC 6265 cookie-octets), so it can't
  smuggle extra cookies or headers into the request."
  [s]
  (boolean (and (string? s)
                (re-matches #"[\x21\x23-\x2B\x2D-\x3A\x3C-\x5B\x5D-\x7E]+" s))))

;; ------------------------------------------------------------------ sessions

(defn read-sessions
  "The {year session} map in `file`, or {} when there is none."
  [file]
  (if (fs/exists? file)
    (let [m (edn/read-string (slurp (str file)))]
      (if (map? m) m {}))
    {}))

(defn- owner-only! [file]
  (when-not (fs/windows?)
    (fs/set-posix-file-permissions file "rw-------")))

(defn store-session!
  "Save `session` for `year` in `file`, readable only by its owner."
  [file year session]
  (when-not (valid-session? session)
    (throw (ex-info "That doesn't look like a session cookie value." {})))
  (let [sessions (assoc (read-sessions file) year session)]
    (when-not (fs/exists? file)
      (fs/create-file file))
    ;; Restrict before writing, so the secret is never world-readable.
    (owner-only! file)
    (spit (str file) (pr-str sessions))))

(defn session-for
  "AOC_SESSION if set, otherwise the session `bb auth` stored for `year`."
  [file year]
  (or (not-empty (System/getenv "AOC_SESSION"))
      (get (read-sessions file) year)))

;; --------------------------------------------------------------------- fetch

(defn input-path [dir day]
  (str (fs/path dir (format "day%02d.txt" day))))

(defn fetch!
  "Download the input for `year` and `day` into `dir` unless it's already there.
  Returns a map whose :result says what happened. `client` is passed to
  babashka.http-client; tests pass a function in its place."
  [{:keys [dir sessions-file year day client]}]
  (let [path (input-path dir day)]
    (cond
      (fs/exists? path)
      {:result :already-saved :path path}

      (not (valid-session? (session-for sessions-file year)))
      {:result :no-session :year year}

      :else
      (let [url  (format "https://adventofcode.com/%d/day/%d/input" year day)
            resp (http/get url (cond-> {:headers {"Cookie"     (str "session=" (session-for sessions-file year))
                                                  "User-Agent" "github.com/lambduhh/clojure-template-aoc (bb get)"}
                                        :timeout 30000
                                        :throw   false}
                                 client (assoc :client client)))]
        (if (= 200 (:status resp))
          (let [tmp (fs/create-temp-file {:dir (fs/create-dirs dir)})]
            (spit (str tmp) (:body resp))
            (fs/move tmp path {:replace-existing true :atomic-move true})
            {:result :saved :path path :url url})
          {:result :http-error :status (:status resp) :url url})))))

;; --------------------------------------------------------------------- tasks

(defn- fail! [& msg]
  (binding [*out* *err*] (apply println msg))
  (System/exit 1))

(def ^:private year-spec
  {:year {:coerce :long :desc "Puzzle year. Defaults to the current year."}})

(defn auth-task
  "bb auth [--year 2026]: prompt for the session cookie and store it."
  [args]
  (let [{:keys [year] :or {year (current-year)}} (cli/parse-opts args {:spec year-spec})
        _       (when-not (valid-year? year) (fail! "No Advent of Code for year" year))
        console (System/console)
        session (str/trim (or (if console
                                (some-> (.readPassword console "Session cookie for %d: " (object-array [year]))
                                        String.)
                                (read-line))
                              ""))]
    (when-not (valid-session? session)
      (fail! "That doesn't look like a session cookie value. Nothing was saved."))
    (store-session! session-file year session)
    (println "Saved the session for" year "in" session-file "(git-ignored).")))

(defn get-task
  "bb get [day] [--year 2026]: download a day's input."
  [args]
  (let [{:keys [day year] :or {year (current-year)}}
        (cli/parse-opts args {:spec     (assoc year-spec :day {:coerce :long :desc "Puzzle day, 1-25."})
                              :args->opts [:day]})
        day (or day (today) (fail! "Which day? For example: bb get 1"))]
    (when-not (valid-year? year) (fail! "No Advent of Code for year" year))
    (when-not (valid-day? day) (fail! "The day must be 1 to 25, not" day))
    (let [{:keys [result path status url]}
          (fetch! {:dir inputs-dir :sessions-file session-file :year year :day day})]
      (case result
        :already-saved (println "Already saved:" path)
        :saved         (println "Saved" url "to" path)
        :no-session    (fail! (str "No session for " year ". Run: bb auth --year " year))
        :http-error    (fail! (str "Advent of Code answered " status " for " url ".\n"
                                   (if (= 404 status)
                                     "That puzzle may not be unlocked yet."
                                     "Your session may have expired. Run bb auth again.")))))))
