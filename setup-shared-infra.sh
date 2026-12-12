#!/usr/bin/env bash
set -euo pipefail

REGION="${1:-us-east-1}"
PROJECT_NAME="${2:-express-compute-managed-k8s-infra}"
INSTANCE_TYPE_ARM64="${3:-c6g.xlarge}"
INSTANCE_TYPE_X86="${4:-m7i.large}"
DISK_SIZE_GB="${5:-20}"
ENABLE_NAT_GATEWAY="${6:-false}"
ENABLE_CLIENT_VPC_PEERING="${7:-false}"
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

CLIENT_VPC_ID="disabled"
CLIENT_VPC_CIDR="0.0.0.0/32"
CLIENT_ROUTE_TABLE_ID="disabled"
if [[ "${ENABLE_CLIENT_VPC_PEERING}" == "true" ]]; then
  echo "==> Discovering default client/team VPC in ${REGION}..."
  CLIENT_VPC_ID=$(aws ec2 describe-vpcs --region "${REGION}" \
    --filters Name=isDefault,Values=true \
    --query 'Vpcs[0].VpcId' --output text)
  CLIENT_VPC_CIDR=$(aws ec2 describe-vpcs --region "${REGION}" \
    --vpc-ids "${CLIENT_VPC_ID}" \
    --query 'Vpcs[0].CidrBlock' --output text)
  CLIENT_ROUTE_TABLE_ID=$(aws ec2 describe-route-tables --region "${REGION}" \
    --filters Name=vpc-id,Values="${CLIENT_VPC_ID}" Name=association.main,Values=true \
    --query 'RouteTables[0].RouteTableId' --output text)
  if [[ -z "${CLIENT_VPC_ID}" || "${CLIENT_VPC_ID}" == "None" || \
        -z "${CLIENT_ROUTE_TABLE_ID}" || "${CLIENT_ROUTE_TABLE_ID}" == "None" ]]; then
    echo "ERROR: Could not discover default VPC and its main route table in ${REGION}" >&2
    exit 1
  fi
  python3 - "${VPC_CIDR}" "${CLIENT_VPC_CIDR}" <<'PY'
import ipaddress
import sys
cluster = ipaddress.ip_network(sys.argv[1], strict=False)
client = ipaddress.ip_network(sys.argv[2], strict=False)
if cluster.overlaps(client):
    raise SystemExit(f"ERROR: Express Compute VPC CIDR {cluster} overlaps client VPC CIDR {client}")
PY
  echo "    Client VPC: ${CLIENT_VPC_ID} (${CLIENT_VPC_CIDR})"
  echo "    Client main route table: ${CLIENT_ROUTE_TABLE_ID}"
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
  --parameters ExpressComputeManagedK8sInfraStack:EnableClientVpcPeering="${ENABLE_CLIENT_VPC_PEERING}" \
  --parameters ExpressComputeManagedK8sInfraStack:ClientVpcId="${CLIENT_VPC_ID}" \
  --parameters ExpressComputeManagedK8sInfraStack:ClientVpcCidr="${CLIENT_VPC_CIDR}" \
  --parameters ExpressComputeManagedK8sInfraStack:ClientRouteTableId="${CLIENT_ROUTE_TABLE_ID}" \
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
