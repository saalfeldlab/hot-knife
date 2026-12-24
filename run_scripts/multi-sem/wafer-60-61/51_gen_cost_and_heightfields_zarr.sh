#!/bin/bash

set -e

# Generates cost and heightfields for one stack from an aligned zarr volume (zarr v2, zstd or gzip but not blosc).
# Parameters are the same as those in SparkComputeCostMultiSemBatch except for the paths and the cost block size.

if (( $# != 2 )); then
  echo "
USAGE: $0 <number of executors> <raw stack>

Example: $0 60 w61_s070_r00
"
  exit 1
fi

NUM_EXECUTORS="$1"
RAW_STACK="$2"

if ! [[ ${NUM_EXECUTORS} =~ ^[0-9]+$ ]] || (( NUM_EXECUTORS < 2 || NUM_EXECUTORS > 500 )); then
  echo "ERROR: number of executors must be between 2 and 500 (not '${NUM_EXECUTORS}')"
  exit 1
fi
if ! [[ ${RAW_STACK} =~ ^(w[0-9]+)_s([0-9]{2})[0-9]_r[0-9]{2}$ ]]; then
  echo "ERROR: raw stack must look like w61_s070_r00 (not '${RAW_STACK}')"
  exit 1
fi
PROJECT="${BASH_REMATCH[1]}_serial_${BASH_REMATCH[2]}0_to_${BASH_REMATCH[2]}9"

N5_PATH="gs://janelia-spark-test/hess_wafers_60_61_export"
ZARR_PATH="${N5_PATH}/align_new/${RAW_STACK}/${RAW_STACK}_8nm_zstd.zarr"
MASK_PATH="${N5_PATH}/align_new/${RAW_STACK}/${RAW_STACK}_8nm_mask.zarr"

# same names as in RawStack so that later steps find the results
STACK="${RAW_STACK}_gc_bc_par_cc_aso_3d_s3i"
COST_DATASET="/cost_v4/${PROJECT}/${STACK}"
HF_DATASET="/heightfields_v4/${PROJECT}/${STACK}"

# existing cost would be silently reused
for DATASET in "${COST_DATASET}" "${HF_DATASET}"; do
  if gcloud storage ls "${N5_PATH}${DATASET}" 2>/dev/null | grep -q .; then
    echo "ERROR: ${N5_PATH}${DATASET} already exists"
    exit 1
  fi
done

ARGV="--inputN5Path=${ZARR_PATH} --inputN5Group=/s0 --maskN5Path=${MASK_PATH} --maskN5Group=/s0 --outputN5Path=${N5_PATH} --costN5Group=${COST_DATASET}"
ARGV="${ARGV} --costBlockSize=1024,1024,96 --firstStepScaleNumber=1"
ARGV="${ARGV} --costSteps=2,2,1 --costSteps=2,2,1 --costSteps=2,2,1 --costSteps=2,2,1"
ARGV="${ARGV} --bottomLayerCost=215 --median --smoothCost"
ARGV="${ARGV} --surfaceN5Output=${HF_DATASET} --surfaceBlockSize=1024,1024 --surfaceOutputBlockSize=4096,4096"
ARGV="${ARGV} --surfaceFirstScale=4 --surfaceLastScale=1 --maxDeltaZ=0.2"

CLASS="org.janelia.saalfeldlab.hotknife.SparkComputeCostMultiSem"
GS_JAR_URL="gs://janelia-spark-test/library/hot-knife-0.0.7-SNAPSHOT.jar"

# see 51_gen_cost_and_heightfields_n5_batch.sh for the reasons behind these settings
CORES=4
MEMORY_MB=$(( CORES * 22300 ))
SPARK_PROPS="spark.dataproc.driver.compute.tier=premium,spark.dataproc.executor.compute.tier=premium"
SPARK_PROPS="${SPARK_PROPS},spark.default.parallelism=240,spark.executor.instances=${NUM_EXECUTORS}"
SPARK_PROPS="${SPARK_PROPS},spark.executor.cores=${CORES},spark.executor.memory=${MEMORY_MB}m"
SPARK_PROPS="${SPARK_PROPS},spark.driver.cores=${CORES},spark.driver.memory=${MEMORY_MB}m"
SPARK_PROPS="${SPARK_PROPS},spark.dynamicAllocation.enabled=false,spark.dataproc.executor.disk.size=250g"

BATCH_NAME="cost-hf-zarr-$(date +"%Y%m%d-%H%M%S")-${RAW_STACK//_/-}"

echo "
submitting ${BATCH_NAME} with:
  ${ARGV}
"

# shellcheck disable=SC2086
gcloud dataproc batches submit spark \
  --region=us-east4 \
  --ttl=24h \
  --jars=${GS_JAR_URL} \
  --class=${CLASS} \
  --batch="${BATCH_NAME}" \
  --version=1.1 \
  --properties="${SPARK_PROPS}" \
  --async \
  -- \
  ${ARGV}
