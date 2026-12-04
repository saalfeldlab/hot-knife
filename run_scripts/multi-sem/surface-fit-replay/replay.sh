#!/bin/bash

# Local replay of the multi-sem surface fit (SparkSurfaceFit) against an archived cluster run,
# to test slope and distance parameters in seconds instead of hours.
#
# Read SURFACE_FIT_TUNING.md in the repository root first, it explains what each step is for,
# what the numbers mean and what has to be checked before a setting goes to the cluster.

set -euo pipefail

usage() {
  echo "
USAGE: $0 <command> [arguments]

  build
      compile the project and the tools in this directory (run again after changing either)

  fetch --cost <group> --heightfields <group> [--raw <group>] [--position x,y] [--whole-scale N] [--crop x,y,size] ...
      download blocks of an archived run into the local container (see fetch_blocks.py --help)

  replay <label> <x> <y> <slopes> [windowX windowY margin]
      replay the refinement scales on a crop around the s0 position x,y (see Replay.java)
      slopes: one per scale after the first, coarse to fine, e.g. 0.1,0.3,0.1,0.1,0.1,0.1,0.3 for s7..s1

  evaluate <positions> <labels> [panel labels]
      score and draw replayed surfaces, positions as x_y, the first label is the reference (see evaluate.py)

  scale-fit <scale> <slope> <label> [tasks at once (default 2)] [heap in MB (default 48000)]
      fit one whole scale block-wise through the Spark code path (see ScaleRun.java)

  scale-eval <scale> <label>
      compare a scale-fit result with the archived run and list where the surface moved

  task <scale> <blockX> <blockY> <slope> [heap in MB (default 26800)] [blockSizeX blockSizeY (default 1024 1024)]
      run time and memory of one real fit task (see BlockCost.java)

  mini-make <rawStack> <cropX> <cropY> [cropSize (default 4096)]
  mini-batch <rawStack>
  mini-fit <SparkComputeCostMultiSem arguments>
  mini-eval <rawStack> <x> <y> [heightFieldGroup ...]
      run the real entry points end to end on a small crop (see MiniTools.java)

Environment:
  SURFACE_FIT_REPLAY_WORK   directory for downloads, builds and results (default: ~/surface-fit-replay), several GB
  JAVA8_HOME                Java 8 home used to run everything, Spark 3.4 does not run on newer JVMs without
                            extra flags (default: /usr/libexec/java_home -v 1.8)
  JAVAC                     javac used to compile (default: javac)
"
  exit 1
}

if (( $# < 1 )); then
  usage
fi

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_DIR="$(cd "${SCRIPT_DIR}/../../.." && pwd)"

WORK="${SURFACE_FIT_REPLAY_WORK:-${HOME}/surface-fit-replay}"
N5="${WORK}/local.n5"
MINI_N5="${WORK}/mini.n5"
BUILD="${WORK}/build"
mkdir -p "${WORK}/logs" "${WORK}/replay" "${WORK}/scale"

JAVA8_HOME="${JAVA8_HOME:-$(/usr/libexec/java_home -v 1.8 2>/dev/null || true)}"
JAVAC_BIN="${JAVAC:-javac}"

SPARK_OPTS="-Dspark.ui.enabled=false -Dspark.driver.bindAddress=127.0.0.1 -Dspark.driver.host=127.0.0.1"

# run_java <log name> <heap MB> <extra jvm options> <class> [arguments]: full output goes to the log file,
# the result lines of the tools and the per-scale lines of the fit are printed
run_java() {
  local LOG="${WORK}/logs/${1}.log"
  local HEAP_MB="${2}"
  local JVM_OPTS="${3}"
  shift 3

  if [[ ! -x "${JAVA8_HOME}/bin/java" ]]; then
    echo "ERROR: no Java 8 found, set JAVA8_HOME"
    exit 1
  fi
  if [[ ! -f "${BUILD}/classpath.txt" ]]; then
    echo "ERROR: ${BUILD} is missing, run '$0 build' first"
    exit 1
  fi

  local STATUS=0
  # shellcheck disable=SC2086
  "${JAVA8_HOME}/bin/java" -Xmx${HEAP_MB}m -Djava.awt.headless=true ${JVM_OPTS} \
    -cp "${BUILD}/harness:${BUILD}/classes:$(cat "${BUILD}/classpath.txt")" "$@" > "${LOG}" 2>&1 || STATUS=$?

  grep -E '^(REPLAY|SCALE|EVAL|BLOCK|MINI)\||^Processing scale|^max step size|^fitting with|^reblock ' "${LOG}" || true
  if (( STATUS != 0 )); then
    echo "FAILED (exit ${STATUS}), see ${LOG}:"
    grep -E 'OutOfMemoryError|Exception' "${LOG}" | grep -v -i 'blosc\|UnsatisfiedLink\|HADOOP_HOME' | head -5
    exit "${STATUS}"
  fi
}

COMMAND="${1}"
shift

case "${COMMAND}" in

  build)
    rm -rf "${BUILD}/classes" "${BUILD}/harness"
    mkdir -p "${BUILD}/classes" "${BUILD}/harness"
    cd "${REPO_DIR}"
    mvn -o -q dependency:build-classpath -Dmdep.outputFile="${BUILD}/classpath.txt" > "${WORK}/logs/classpath.log" 2>&1 ||
      mvn -q dependency:build-classpath -Dmdep.outputFile="${BUILD}/classpath.txt" > "${WORK}/logs/classpath.log" 2>&1

    # compile for Java 8 so that everything runs on the Java 8 JVM that local Spark needs
    RELEASE="--release 8"
    if "${JAVAC_BIN}" -version 2>&1 | grep -q ' 1\.'; then
      RELEASE=""
    fi
    find src/main/java -name '*.java' > "${BUILD}/sources.txt"
    # shellcheck disable=SC2086
    "${JAVAC_BIN}" ${RELEASE} -encoding UTF-8 -nowarn -d "${BUILD}/classes" -cp "$(cat "${BUILD}/classpath.txt")" @"${BUILD}/sources.txt" 2>&1 | grep -v '^Note:' || true
    cp -R src/main/resources/. "${BUILD}/classes/"
    # shellcheck disable=SC2086
    "${JAVAC_BIN}" ${RELEASE} -encoding UTF-8 -nowarn -d "${BUILD}/harness" -cp "${BUILD}/classes:$(cat "${BUILD}/classpath.txt")" "${SCRIPT_DIR}"/*.java 2>&1 | grep -v '^Note:' || true
    for CLASS in Replay ScaleRun BlockCost MiniTools; do
      if [[ ! -f "${BUILD}/harness/${CLASS}.class" ]]; then
        echo "ERROR: ${CLASS} did not compile"
        exit 1
      fi
    done
    echo "built project at $(git rev-parse --short HEAD) ($(git branch --show-current)) and tools into ${BUILD}"
    ;;

  fetch)
    python3 "${SCRIPT_DIR}/fetch_blocks.py" --out "${N5}" "$@"
    ;;

  replay)
    if (( $# < 4 )); then usage; fi
    LABEL="${1}"; X="${2}"; Y="${3}"; SLOPES="${4}"
    shift 4
    run_java "replay_${X}_${Y}_${LABEL}" 10000 "" Replay "${N5}" "${WORK}/replay/${X}_${Y}.${LABEL}" "${X}" "${Y}" "${SLOPES}" "$@"
    ;;

  evaluate)
    if (( $# < 2 )); then usage; fi
    python3 "${SCRIPT_DIR}/evaluate.py" "${WORK}/replay" "$@"
    ;;

  scale-fit)
    if (( $# < 3 )); then usage; fi
    SCALE="${1}"; SLOPE="${2}"; LABEL="${3}"; TASKS="${4:-2}"; HEAP_MB="${5:-48000}"
    run_java "scale_s${SCALE}_${LABEL}" "${HEAP_MB}" "-Dspark.master=local[${TASKS}] ${SPARK_OPTS}" \
      ScaleRun fit "${N5}" "${SCALE}" "${SLOPE}" "/scale_${LABEL}"
    ;;

  scale-eval)
    if (( $# < 2 )); then usage; fi
    SCALE="${1}"; LABEL="${2}"
    DUMP="${WORK}/scale/s${SCALE}_${LABEL}.bin"
    run_java "scale_eval_s${SCALE}_${LABEL}" 8000 "" ScaleRun eval "${N5}" "${SCALE}" "/scale_${LABEL}" "${DUMP}"
    FACTOR=$(python3 -c "import json,sys; print(json.load(open(sys.argv[1]))['downsamplingFactors'][0])" "${N5}/cost/s${SCALE}/attributes.json")
    python3 "${SCRIPT_DIR}/scale_changes.py" "${DUMP}" "${FACTOR}" "${WORK}/scale/s${SCALE}_${LABEL}.png"
    ;;

  task)
    if (( $# < 4 )); then usage; fi
    SCALE="${1}"; BLOCK_X="${2}"; BLOCK_Y="${3}"; SLOPE="${4}"; HEAP_MB="${5:-26800}"
    shift 4
    if (( $# > 0 )); then shift; fi
    run_java "task_s${SCALE}_${BLOCK_X}_${BLOCK_Y}_${SLOPE}_${HEAP_MB}" "${HEAP_MB}" "" \
      BlockCost "${N5}" "${SCALE}" "${BLOCK_X}" "${BLOCK_Y}" "${SLOPE}" "$@"
    ;;

  mini-make)
    if (( $# < 3 )); then usage; fi
    rm -rf "${MINI_N5}"
    run_java "mini_make" 16000 "" MiniTools make "${MINI_N5}" "${N5}" "${1}" "${2}" "${3}" "${4:-4096}"
    ;;

  mini-batch)
    if (( $# < 1 )); then usage; fi
    run_java "mini_batch" 32000 "-Dspark.master=local[8] ${SPARK_OPTS}" \
      org.janelia.saalfeldlab.hotknife.SparkComputeCostMultiSemBatch --n5PathInput "${MINI_N5}" --raw "${1}"
    ;;

  mini-fit)
    run_java "mini_fit" 32000 "-Dspark.master=local[8] ${SPARK_OPTS}" MiniTools fit "${MINI_N5}" "$@"
    ;;

  mini-eval)
    if (( $# < 3 )); then usage; fi
    run_java "mini_eval" 8000 "" MiniTools eval "${MINI_N5}" "$@"
    ;;

  *)
    usage
    ;;
esac
