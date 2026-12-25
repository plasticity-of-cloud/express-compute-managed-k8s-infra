# Express Compute Infra — Shared Infrastructure

Shared AWS infrastructure for the Express Compute platform for express Kubernetes deployments, first release includes eks-d-xpress. Deployed as a single AWS CDK stack. Provisions the VPC, EC2 launch templates, ECR pull-through cache, and S3 endpoint used by all Express Compute tenants.

> Tenant control plane provisioning (EC2, IAM, SQS, cluster bootstrap) lives in a separate project.

## What This Deploys

- **VPC** `10.0.0.0/16` — IGW, NAT subnet, public + private route tables
- **S3 Gateway Endpoint** — keeps ECR pulls and Karpenter pricing data off NAT
- **ECR Pull-Through Cache** — `public.ecr.aws` and `registry.k8s.io` mirrored into your account ECR
- **4 EC2 Launch Templates** — (spot + on-demand) × (arm64 + x86_64), IMDS v2, encrypted EBS, no AMI ID
- **VPC Flow Logs** — CloudWatch, 1-week retention
- **SSM Parameters** — VPC ID + all 4 LT IDs published for consumers

## Usage

```bash
# Deploy
./setup-shared-infra.sh [region] [projectName]

# Destroy
./delete-shared-infra.sh [region] [projectName]
```

Defaults: `region=us-east-1`, `projectName=ecp-managed-k8s-infra`.

## Prerequisites

- AWS CLI configured
- CDK CLI (`npm i -g aws-cdk`)
- Java 21 + Maven 3

## Configuration

All options can be customized in two ways:

1. **Edit `infra/cdk.json`** — changes the defaults permanently for all future deploys.
2. **Pass `--context` flags** at deploy time — overrides defaults without modifying files.

### Available Options

| Key | Default | Notes |
|-----|---------|-------|
| `projectName` | `ecp-managed-k8s-infra` | Used in resource names and SSM paths |
| `instanceTypeArm64` | `c6g.xlarge` | Must support hibernation (spot LTs) |
| `instanceTypeX86_64` | `m7i.large` | Must support hibernation (spot LTs) |
| `diskSizeGb` | `20` | Root EBS volume size in GiB |
| `enableNatGateway` | `false` | Enable if workers need general internet egress |
| `VpcCidr` | `10.0.0.0/16` | Shared Express Compute cluster VPC CIDR |
| `NatSubnetCidr` | `10.0.0.0/24` | Shared NAT/public infrastructure subnet CIDR |
| `TenantPrivateSubnetPoolCidr` | `10.0.16.0/19` | Parent pool for tenant private `/24` subnets |
| `TenantPublicSubnetPoolCidr` | `10.0.64.0/19` | Parent pool for tenant public `/24` subnets |
| `TenantSubnetPrefix` | `24` | Prefix allocated to each tenant public/private subnet |
| `EnableAccessVpcPeering` | `false` | Create same-account/same-Region peering to an explicit Access VPC. |
| `AccessVpcId` | `disabled` | Dedicated workstation/CI/admin VPC ID. Required when peering is enabled. |
| `AccessVpcCidr` | `0.0.0.0/32` | Dedicated Access VPC CIDR. Required when peering is enabled. |
| `AccessVpcRouteTableId` | `disabled` | Access VPC route table that receives the Express Compute VPC route. Required when peering is enabled. |

### Overriding at Deploy Time

```bash
# Override instance types and enable NAT
cd infra
cdk deploy ExpressComputeManagedK8sInfraStack \
  --context instanceTypeArm64=m7g.xlarge \
  --context enableNatGateway=true \
  --require-approval never
```

Use the convenience script with peering disabled by default:

```bash
# region project arm64 x86 disk NAT access-vpc-peering
./setup-shared-infra.sh us-east-1 express-compute-managed-k8s-infra \
  c6g.xlarge m7i.large 20 false false
```

To enable private Kubernetes API access, explicitly supply a dedicated workstation/CI/admin Access VPC. The script never discovers or peers with the default VPC automatically:

```bash
ACCESS_VPC_ID=vpc-0123456789abcdef0 \
ACCESS_VPC_CIDR=10.30.0.0/16 \
ACCESS_VPC_ROUTE_TABLE_ID=rtb-0123456789abcdef0 \
./setup-shared-infra.sh us-east-1 express-compute-managed-k8s-infra \
  c6g.xlarge m7i.large 20 false true
```

```bash
VPC_CIDR=10.20.0.0/16 \
NAT_SUBNET_CIDR=10.20.0.0/24 \
TENANT_PRIVATE_SUBNET_POOL_CIDR=10.20.16.0/19 \
TENANT_PUBLIC_SUBNET_POOL_CIDR=10.20.64.0/19 \
./setup-shared-infra.sh us-east-1 express-compute-managed-k8s-infra
```

## Tenant Subnet Allocation

This stack creates the VPC (`10.0.0.0/16`) but only provisions one subnet — the NAT subnet (`10.0.0.0/24` in AZ-a). Tenant provisioners are responsible for creating their own subnets within the VPC.

### Default CIDR Allocation Map

```text
10.0.0.0/16 (VPC, configurable)
│
├── 10.0.0.0/24   — shared NAT/public infrastructure subnet
├── 10.0.16.0/19  — configurable tenant private-subnet allocation pool
├── 10.0.64.0/19  — configurable tenant public-subnet allocation pool
└── remaining CIDR — available for customer-defined expansion
```

The tenant service allocates non-overlapping child subnets from these two published pools. It does not rely on a fixed `10.0.<index>` layout.

### Guidelines for Tenant Provisioners

1. Keep the public/private pools inside the configured VPC CIDR and ensure they do not overlap each other or the NAT subnet.
2. The tenant service discovers existing VPC subnet CIDRs and selects the first free child prefix from each pool.
3. Associate public child subnets with the managed public route table and private child subnets with the managed private route table.
4. When Access VPC peering is enabled, the managed stack adds return routes to both cluster route tables. The access VPC route table receives only a route to the Express Compute VPC CIDR.
5. Reserve adequate address capacity for retained k3s API ENIs, VPC CNI prefix delegation, worker nodes, and future dedicated Pod subnets.

### NAT Egress

- When `EnableNatGateway=false` (default): private subnets have **no internet egress**. S3 is reachable via the gateway endpoint.
- When `EnableNatGateway=true`: the private route table has a default route through NAT. All private subnets associated with it get internet egress.

## SSM Outputs

| Path | Value |
|------|-------|
| `/express-compute/infra/network/vpc-id` | Express Compute shared VPC ID |
| `/express-compute/infra/network/vpc-cidr` | Express Compute shared VPC CIDR |
| `/express-compute/infra/network/tenant-public-subnet-pool-cidr` | Tenant public-subnet allocation pool |
| `/express-compute/infra/network/tenant-private-subnet-pool-cidr` | Tenant private-subnet allocation pool |
| `/express-compute/infra/network/tenant-subnet-prefix` | Tenant child subnet prefix |
| `/express-compute/infra/network/access-vpc-peering-enabled` | `true` or `false` |
| `/express-compute/infra/network/access-vpc-cidr` | Peered Access VPC CIDR or `0.0.0.0/32` when disabled |
| `/express-compute/infra/network/nat-gateway-enabled` | `true` or `false` |
| `/express-compute/infra/launch-template/{eks-d\|k3s}/{arch}/{spot\|ondemand}` | Launch template ID |

## Directory Structure

```
express-compute-infra/
├── setup-shared-infra.sh
├── delete-shared-infra.sh
├── infra/
│   ├── cdk.json
│   ├── pom.xml
│   └── src/main/java/cloud/plasticity/ecp/
│       ├── EcpManagedK8sInfraApp.java
│       └── SharedInfraStack.java
└── archived/           # Legacy Terraform + eks-d-setup scripts
```
