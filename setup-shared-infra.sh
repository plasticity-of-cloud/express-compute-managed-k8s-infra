#!/usr/bin/env bash
set -euo pipefail

REGION="${1:-us-east-1}"
PROJECT_NAME="${2:-express-compute-managed-k8s-infra}"
INSTANCE_TYPE_ARM64="${3:-c6g.xlarge}"
INSTANCE_TYPE_X86="${4:-m7i.large}"
DISK_SIZE_GB="${5:-20}"
ENABLE_NAT_GATEWAY="${6:-false}"
ENABLE_ACCESS_VPC_PEERING="${7:-false}"
VPC_CIDR="${VPC_CIDR:-10.0.0.0/16}"
NAT_SUBNET_CIDR="${NAT_SUBNET_CIDR:-10.0.0.0/24}"
TENANT_PUBLIC_SUBNET_POOL_CIDR="${TENANT_PUBLIC_SUBNET_POOL_CIDR:-10.0.64.0/19}"
TENANT_PRIVATE_SUBNET_POOL_CIDR="${TENANT_PRIVATE_SUBNET_POOL_CIDR:-10.0.16.0/19}"
TENANT_SUBNET_PREFIX="${TENANT_SUBNET_PREFIX:-24}"

echo "╔══════════════════════════════════════════════╗"
echo "║   Express Compute Shared VPC — Deploy (CDK)           ║"
echo "╚══════════════════════════════════════════════╝"
echo ""
echo "  Region:  ${REGION}"
echo "  Project: ${PROJECT_NAME}"
echo ""

export CDK_DEFAULT_REGION="${REGION}"
export AWS_REGION="${REGION}"
export CDK_DEFAULT_ACCOUNT=$(aws sts get-caller-identity --query Account --output text)

CDK_DIR="$(dirname "$0")/infra"

ACCESS_VPC_ID="${ACCESS_VPC_ID:-disabled}"
ACCESS_VPC_CIDR="${ACCESS_VPC_CIDR:-0.0.0.0/32}"
ACCESS_VPC_ROUTE_TABLE_ID="${ACCESS_VPC_ROUTE_TABLE_ID:-disabled}"
if [[ "${ENABLE_ACCESS_VPC_PEERING}" == "true" ]]; then
  if [[ -z "${ACCESS_VPC_ID}" || "${ACCESS_VPC_ID}" == "disabled" || \
        -z "${ACCESS_VPC_CIDR}" || "${ACCESS_VPC_CIDR}" == "0.0.0.0/32" || \
        -z "${ACCESS_VPC_ROUTE_TABLE_ID}" || "${ACCESS_VPC_ROUTE_TABLE_ID}" == "disabled" ]]; then
    cat >&2 <<'EOF'
ERROR: Access VPC peering requires explicit Access VPC values.
Set ACCESS_VPC_ID, ACCESS_VPC_CIDR, and ACCESS_VPC_ROUTE_TABLE_ID.
The deployment script never discovers or peers with the default VPC automatically.
EOF
    exit 1
  fi
  ACTUAL_ACCESS_VPC_CIDR=$(aws ec2 describe-vpcs --region "${REGION}" \
    --vpc-ids "${ACCESS_VPC_ID}" --query 'Vpcs[0].CidrBlock' --output text)
  ACTUAL_ACCESS_ROUTE_TABLE_VPC_ID=$(aws ec2 describe-route-tables --region "${REGION}" \
    --route-table-ids "${ACCESS_VPC_ROUTE_TABLE_ID}" --query 'RouteTables[0].VpcId' --output text)
  if [[ "${ACTUAL_ACCESS_VPC_CIDR}" != "${ACCESS_VPC_CIDR}" ]]; then
    echo "ERROR: ACCESS_VPC_CIDR ${ACCESS_VPC_CIDR} does not match ${ACCESS_VPC_ID} (${ACTUAL_ACCESS_VPC_CIDR})" >&2
    exit 1
  fi
  if [[ "${ACTUAL_ACCESS_ROUTE_TABLE_VPC_ID}" != "${ACCESS_VPC_ID}" ]]; then
    echo "ERROR: ACCESS_VPC_ROUTE_TABLE_ID ${ACCESS_VPC_ROUTE_TABLE_ID} does not belong to ${ACCESS_VPC_ID}" >&2
    exit 1
  fi
  python3 - "${VPC_CIDR}" "${ACCESS_VPC_CIDR}" <<'PY'
import ipaddress
import sys
cluster = ipaddress.ip_network(sys.argv[1], strict=False)
access = ipaddress.ip_network(sys.argv[2], strict=False)
if cluster.overlaps(access):
    raise SystemExit(f"ERROR: Express Compute VPC CIDR {cluster} overlaps Access VPC CIDR {access}")
PY
  echo "    Access VPC: ${ACCESS_VPC_ID} (${ACCESS_VPC_CIDR})"
  echo "    Access VPC route table: ${ACCESS_VPC_ROUTE_TABLE_ID}"
fi

echo "==> Bootstrapping CDK environment (idempotent)..."
cdk bootstrap "aws://${CDK_DEFAULT_ACCOUNT}/${REGION}" --quiet
echo "    ✓ CDK bootstrap complete"

echo ""
echo "==> Building CDK bundle (mvn compile)..."
mvn -e -q clean compile -f "${CDK_DIR}/pom.xml"
echo "    ✓ CDK bundle built"

echo ""
echo "==> Synthesizing CloudFormation template..."
cd "${CDK_DIR}"
cdk synth ExpressComputeManagedK8sInfraStack \
  --context projectName="${PROJECT_NAME}" \
  --quiet
echo "    ✓ Template: cdk/cdk.out/ExpressComputeManagedK8sInfraStack.template.json"

echo ""
echo "==> Deploying shared infrastructure..."
cdk deploy ExpressComputeManagedK8sInfraStack \
  --context projectName="${PROJECT_NAME}" \
  --parameters ExpressComputeManagedK8sInfraStack:ProjectName="${PROJECT_NAME}" \
  --parameters ExpressComputeManagedK8sInfraStack:InstanceTypeArm64="${INSTANCE_TYPE_ARM64}" \
  --parameters ExpressComputeManagedK8sInfraStack:InstanceTypeX86="${INSTANCE_TYPE_X86}" \
  --parameters ExpressComputeManagedK8sInfraStack:DiskSizeGb="${DISK_SIZE_GB}" \
  --parameters ExpressComputeManagedK8sInfraStack:EnableNatGateway="${ENABLE_NAT_GATEWAY}" \
  --parameters ExpressComputeManagedK8sInfraStack:EnableAccessVpcPeering="${ENABLE_ACCESS_VPC_PEERING}" \
  --parameters ExpressComputeManagedK8sInfraStack:AccessVpcId="${ACCESS_VPC_ID}" \
  --parameters ExpressComputeManagedK8sInfraStack:AccessVpcCidr="${ACCESS_VPC_CIDR}" \
  --parameters ExpressComputeManagedK8sInfraStack:AccessVpcRouteTableId="${ACCESS_VPC_ROUTE_TABLE_ID}" \
  --parameters ExpressComputeManagedK8sInfraStack:VpcCidr="${VPC_CIDR}" \
  --parameters ExpressComputeManagedK8sInfraStack:NatSubnetCidr="${NAT_SUBNET_CIDR}" \
  --parameters ExpressComputeManagedK8sInfraStack:TenantPublicSubnetPoolCidr="${TENANT_PUBLIC_SUBNET_POOL_CIDR}" \
  --parameters ExpressComputeManagedK8sInfraStack:TenantPrivateSubnetPoolCidr="${TENANT_PRIVATE_SUBNET_POOL_CIDR}" \
  --parameters ExpressComputeManagedK8sInfraStack:TenantSubnetPrefix="${TENANT_SUBNET_PREFIX}" \
  --parameters ExpressComputeManagedK8sInfraStack:Region="${REGION}" \
  --require-approval never

echo ""
echo "╔══════════════════════════════════════════════╗"
echo "║   Shared infrastructure deployed             ║"
echo "╚══════════════════════════════════════════════╝"
