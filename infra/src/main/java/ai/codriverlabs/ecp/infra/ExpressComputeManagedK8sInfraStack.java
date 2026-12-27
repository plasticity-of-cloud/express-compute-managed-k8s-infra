package ai.codriverlabs.ecp;

import software.amazon.awscdk.CfnCondition;
import software.amazon.awscdk.CfnParameter;
import software.amazon.awscdk.CfnTag;
import software.amazon.awscdk.Fn;
import software.amazon.awscdk.RemovalPolicy;
import software.amazon.awscdk.Stack;
import software.amazon.awscdk.StackProps;
import software.amazon.awscdk.services.ec2.CfnEIP;
import software.amazon.awscdk.services.ec2.CfnFlowLog;
import software.amazon.awscdk.services.ec2.CfnInternetGateway;
import software.amazon.awscdk.services.ec2.CfnLaunchTemplate;
import software.amazon.awscdk.services.ec2.CfnNatGateway;
import software.amazon.awscdk.services.ec2.CfnRoute;
import software.amazon.awscdk.services.ec2.CfnRouteTable;
import software.amazon.awscdk.services.ec2.CfnSubnet;
import software.amazon.awscdk.services.ec2.CfnSubnetRouteTableAssociation;
import software.amazon.awscdk.services.ec2.CfnVPC;
import software.amazon.awscdk.services.ec2.CfnVPCEndpoint;
import software.amazon.awscdk.services.ec2.CfnVPCGatewayAttachment;
import software.amazon.awscdk.services.ecr.CfnPullThroughCacheRule;
import software.amazon.awscdk.services.iam.PolicyStatement;
import software.amazon.awscdk.services.iam.Role;
import software.amazon.awscdk.services.iam.ServicePrincipal;
import software.amazon.awscdk.services.logs.LogGroup;
import software.amazon.awscdk.services.logs.RetentionDays;
import software.amazon.awscdk.services.ssm.StringParameter;
import software.constructs.Construct;

import java.util.List;

public class ExpressComputeManagedK8sInfraStack extends Stack {

    public ExpressComputeManagedK8sInfraStack(Construct scope, String id, StackProps props) {
        super(scope, id, props);

        // ── CloudFormation Parameters (all runtime-configurable) ──────────────
        CfnParameter pProjectName = CfnParameter.Builder.create(this, "ProjectName")
                .type("String").build();
        CfnParameter pInstanceTypeArm64 = CfnParameter.Builder.create(this, "InstanceTypeArm64")
                .type("String").build();
        CfnParameter pInstanceTypeX86 = CfnParameter.Builder.create(this, "InstanceTypeX86")
                .type("String").build();
        CfnParameter pDiskSizeGb = CfnParameter.Builder.create(this, "DiskSizeGb")
                .type("Number").build();
        CfnParameter pEnableNatGateway = CfnParameter.Builder.create(this, "EnableNatGateway")
                .type("String").allowedValues(List.of("true", "false")).build();
        CfnParameter pRegion = CfnParameter.Builder.create(this, "Region")
                .type("String")
                .description("AWS region — must be passed explicitly at deploy time")
                .build();
        CfnParameter pVpcCidr = CfnParameter.Builder.create(this, "VpcCidr")
                .type("String").defaultValue("10.0.0.0/16")
                .description("CIDR for the Express Compute shared cluster VPC")
                .build();
        CfnParameter pNatSubnetCidr = CfnParameter.Builder.create(this, "NatSubnetCidr")
                .type("String").defaultValue("10.0.0.0/24")
                .description("CIDR for the shared NAT/public infrastructure subnet")
                .build();
        CfnParameter pTenantPublicSubnetPoolCidr = CfnParameter.Builder.create(this, "TenantPublicSubnetPoolCidr")
                .type("String").defaultValue("10.0.64.0/19")
                .description("Parent CIDR pool from which tenant public /24 subnets are allocated")
                .build();
        CfnParameter pTenantPrivateSubnetPoolCidr = CfnParameter.Builder.create(this, "TenantPrivateSubnetPoolCidr")
                .type("String").defaultValue("10.0.16.0/19")
                .description("Parent CIDR pool from which tenant private /24 subnets are allocated")
                .build();
        CfnParameter pTenantSubnetPrefix = CfnParameter.Builder.create(this, "TenantSubnetPrefix")
                .type("Number").defaultValue(24)
                .description("Prefix length allocated to each tenant public/private subnet")
                .build();
        CfnParameter pEnableAccessVpcPeering = CfnParameter.Builder.create(this, "EnableAccessVpcPeering")
                .type("String").defaultValue("false").allowedValues(List.of("true", "false"))
                .description("Create same-account/same-Region peering to the Access VPC")
                .build();
        CfnParameter pAccessVpcId = CfnParameter.Builder.create(this, "AccessVpcId")
                .type("String").defaultValue("disabled")
                .description("Access VPC ID; required when EnableAccessVpcPeering=true")
                .build();
        CfnParameter pAccessVpcCidr = CfnParameter.Builder.create(this, "AccessVpcCidr")
                .type("String").defaultValue("0.0.0.0/32")
                .description("Access VPC CIDR; required when EnableAccessVpcPeering=true")
                .build();
        CfnParameter pAccessVpcRouteTableId = CfnParameter.Builder.create(this, "AccessVpcRouteTableId")
                .type("String").defaultValue("disabled")
                .description("Access VPC route table that receives the route to the Express Compute VPC")
                .build();

        // k3s-Xpress parameters
        CfnParameter pK3sInstanceTypeArm64 = CfnParameter.Builder.create(this, "K3sInstanceTypeArm64")
                .type("String")
                .defaultValue("c8g.xlarge")
                .description("k3s-Xpress ARM64 instance type")
                .build();
        CfnParameter pK3sInstanceTypeX86 = CfnParameter.Builder.create(this, "K3sInstanceTypeX86")
                .type("String")
                .defaultValue("m7i.large")
                .description("k3s-Xpress x86_64 instance type")
                .build();
        CfnParameter pK3sDiskSizeGb = CfnParameter.Builder.create(this, "K3sDiskSizeGb")
                .type("Number")
                .defaultValue(15)
                .description("k3s-Xpress root disk size in GiB")
                .build();
        CfnParameter pK3sDataDiskSizeGb = CfnParameter.Builder.create(this, "K3sDataDiskSizeGb")
                .type("Number")
                .defaultValue(2)
                .description("k3s-Xpress data disk size in GiB (SQLite state)")
                .build();

        CfnCondition condNat = CfnCondition.Builder.create(this, "NatEnabled")
                .expression(Fn.conditionEquals(pEnableNatGateway.getValueAsString(), "true")).build();
        CfnCondition condAccessVpcPeering = CfnCondition.Builder.create(this, "AccessVpcPeeringEnabled")
                .expression(Fn.conditionEquals(pEnableAccessVpcPeering.getValueAsString(), "true")).build();

        String projectName        = pProjectName.getValueAsString();
        String instanceTypeArm64  = pInstanceTypeArm64.getValueAsString();
        String instanceTypeX86_64 = pInstanceTypeX86.getValueAsString();
        Number diskSizeGb         = pDiskSizeGb.getValueAsNumber();
        String region             = pRegion.getValueAsString();

        var networking = createNetworking(projectName, condNat,
                pVpcCidr.getValueAsString(), pNatSubnetCidr.getValueAsString());
        createAccessVpcPeering(networking, condAccessVpcPeering,
                pAccessVpcId.getValueAsString(), pAccessVpcCidr.getValueAsString(),
                pAccessVpcRouteTableId.getValueAsString(), projectName);
        createFlowLogs(networking.vpcId(), projectName, region);
        createEcrPullThroughCache();
        createS3Endpoint(networking.vpcId(), networking.publicRtId(), networking.privateRtId(), region);
        createLaunchTemplates(projectName, instanceTypeArm64, instanceTypeX86_64, diskSizeGb, region);
        createK3sLaunchTemplates(projectName,
                pK3sInstanceTypeArm64.getValueAsString(),
                pK3sInstanceTypeX86.getValueAsString(),
                pK3sDiskSizeGb.getValueAsNumber(),
                pK3sDataDiskSizeGb.getValueAsNumber(),
                region);
        createNetworkSsmParams(networking, pEnableNatGateway.getValueAsString(),
                pTenantPublicSubnetPoolCidr.getValueAsString(),
                pTenantPrivateSubnetPoolCidr.getValueAsString(),
                pTenantSubnetPrefix.getValueAsString(),
                pEnableAccessVpcPeering.getValueAsString(),
                pAccessVpcCidr.getValueAsString());
    }

    // ── Networking ────────────────────────────────────────────────────────────

    private record Networking(String vpcId, String vpcCidr, String publicRtId, String privateRtId) {}

    private Networking createNetworking(String projectName, CfnCondition condNat,
                                        String vpcCidr, String natSubnetCidr) {
        CfnVPC vpc = CfnVPC.Builder.create(this, "Vpc")
                .cidrBlock(vpcCidr)
                .enableDnsHostnames(true)
                .enableDnsSupport(true)
                .tags(List.of(
                        tag("Name", projectName + "-shared-vpc"),
                        tag("Project", projectName),
                        tag("ManagedBy", "CDK")))
                .build();

        CfnInternetGateway igw = CfnInternetGateway.Builder.create(this, "Igw")
                .tags(List.of(
                        tag("Name", projectName + "-igw"),
                        tag("Project", projectName)))
                .build();

        CfnVPCGatewayAttachment.Builder.create(this, "IgwAttachment")
                .vpcId(vpc.getRef())
                .internetGatewayId(igw.getRef())
                .build();

        // Fn.getAzs("") uses AWS::Region at deploy time
        String az = Fn.select(0, Fn.getAzs(""));

        CfnSubnet natSubnet = CfnSubnet.Builder.create(this, "NatSubnet")
                .vpcId(vpc.getRef())
                .cidrBlock(natSubnetCidr)
                .availabilityZone(az)
                .mapPublicIpOnLaunch(true)
                .tags(List.of(
                        tag("Name", projectName + "-nat-subnet"),
                        tag("Project", projectName),
                        tag("Type", "NAT")))
                .build();

        CfnEIP natEip = CfnEIP.Builder.create(this, "NatEip")
                .domain("vpc")
                .tags(List.of(
                        tag("Name", projectName + "-nat-eip"),
                        tag("Project", projectName)))
                .build();
        natEip.addDependency(igw);
        natEip.getCfnOptions().setCondition(condNat);

        CfnNatGateway natGw = CfnNatGateway.Builder.create(this, "NatGateway")
                .allocationId(natEip.getAttrAllocationId())
                .subnetId(natSubnet.getRef())
                .tags(List.of(
                        tag("Name", projectName + "-nat-gw"),
                        tag("Project", projectName)))
                .build();
        natGw.getCfnOptions().setCondition(condNat);

        // Public route table
        CfnRouteTable publicRt = CfnRouteTable.Builder.create(this, "PublicRt")
                .vpcId(vpc.getRef())
                .tags(List.of(
                        tag("Name", projectName + "-public-rt"),
                        tag("Project", projectName)))
                .build();

        CfnRoute.Builder.create(this, "PublicDefaultRoute")
                .routeTableId(publicRt.getRef())
                .destinationCidrBlock("0.0.0.0/0")
                .gatewayId(igw.getRef())
                .build();

        CfnSubnetRouteTableAssociation.Builder.create(this, "NatSubnetRtAssoc")
                .subnetId(natSubnet.getRef())
                .routeTableId(publicRt.getRef())
                .build();

        // Private route table
        CfnRouteTable privateRt = CfnRouteTable.Builder.create(this, "PrivateRt")
                .vpcId(vpc.getRef())
                .tags(List.of(
                        tag("Name", projectName + "-private-rt"),
                        tag("Project", projectName)))
                .build();

        CfnRoute privateNatRoute = CfnRoute.Builder.create(this, "PrivateNatRoute")
                .routeTableId(privateRt.getRef())
                .destinationCidrBlock("0.0.0.0/0")
                .natGatewayId(natGw.getRef())
                .build();
        privateNatRoute.getCfnOptions().setCondition(condNat);

        return new Networking(vpc.getRef(), vpcCidr, publicRt.getRef(), privateRt.getRef());
    }

    // ── VPC Flow Logs ─────────────────────────────────────────────────────────

    private void createFlowLogs(String vpcId, String projectName, String region) {
        String logGroupName = "/aws/vpc/" + region + "/" + projectName + "-flow-logs";

        LogGroup logGroup = LogGroup.Builder.create(this, "FlowLogGroup")
                .logGroupName(logGroupName)
                .retention(RetentionDays.ONE_WEEK)
                .removalPolicy(RemovalPolicy.DESTROY)
                .build();

        Role role = Role.Builder.create(this, "FlowLogsRole")
                .roleName(projectName + "-vpc-flow-logs-role-" + region)
                .assumedBy(new ServicePrincipal("vpc-flow-logs.amazonaws.com"))
                .build();

        role.addToPolicy(PolicyStatement.Builder.create()
                .actions(List.of(
                        "logs:CreateLogGroup",
                        "logs:CreateLogStream",
                        "logs:PutLogEvents",
                        "logs:DescribeLogGroups",
                        "logs:DescribeLogStreams"))
                .resources(List.of(
                        logGroup.getLogGroupArn(),
                        logGroup.getLogGroupArn() + ":*"))
                .build());

        CfnFlowLog.Builder.create(this, "FlowLog")
                .resourceId(vpcId)
                .resourceType("VPC")
                .trafficType("ALL")
                .logDestinationType("cloud-watch-logs")
                .logDestination(logGroup.getLogGroupArn())
                .deliverLogsPermissionArn(role.getRoleArn())
                .tags(List.of(
                        tag("Name", projectName + "-vpc-flow-log"),
                        tag("Project", projectName)))
                .build();
    }


    /**
     * Creates an optional same-account, same-Region VPC peering connection.
     * CloudFormation creates the return route in the supplied Access VPC route
     * table, while the shared cluster VPC public/private route tables receive
     * routes back to the Access VPC CIDR. The Access VPC route table is intentionally a
     * deployment parameter: the stack must not guess which default-VPC subnet
     * table is used by workstations or VPC-attached Kiro sessions.
     */
    private void createAccessVpcPeering(Networking networking, CfnCondition enabled,
                                        String accessVpcId, String accessVpcCidr,
                                        String accessVpcRouteTableId, String projectName) {
        var peering = software.amazon.awscdk.services.ec2.CfnVPCPeeringConnection.Builder
            .create(this, "AccessVpcPeering")
            .vpcId(networking.vpcId())
            .peerVpcId(accessVpcId)
            .tags(List.of(
                tag("Name", projectName + "-access-vpc-peering"),
                tag("Project", projectName),
                tag("Purpose", "access-vpc-kubernetes-api-access")))
            .build();
        peering.getCfnOptions().setCondition(enabled);

        var publicRoute = software.amazon.awscdk.services.ec2.CfnRoute.Builder
            .create(this, "PublicRouteToAccessVpc")
            .routeTableId(networking.publicRtId())
            .destinationCidrBlock(accessVpcCidr)
            .vpcPeeringConnectionId(peering.getRef())
            .build();
        publicRoute.getCfnOptions().setCondition(enabled);

        var privateRoute = software.amazon.awscdk.services.ec2.CfnRoute.Builder
            .create(this, "PrivateRouteToAccessVpc")
            .routeTableId(networking.privateRtId())
            .destinationCidrBlock(accessVpcCidr)
            .vpcPeeringConnectionId(peering.getRef())
            .build();
        privateRoute.getCfnOptions().setCondition(enabled);

        var accessVpcRoute = software.amazon.awscdk.services.ec2.CfnRoute.Builder
            .create(this, "AccessVpcRouteToExpressComputeVpc")
            .routeTableId(accessVpcRouteTableId)
            .destinationCidrBlock(networking.vpcCidr())
            .vpcPeeringConnectionId(peering.getRef())
            .build();
        accessVpcRoute.getCfnOptions().setCondition(enabled);
    }

    // ── ECR Pull-Through Cache ────────────────────────────────────────────────

    private void createEcrPullThroughCache() {
        CfnPullThroughCacheRule.Builder.create(this, "EcrPublicCache")
                .ecrRepositoryPrefix("public-ecr")
                .upstreamRegistryUrl("public.ecr.aws")
                .build();

        CfnPullThroughCacheRule.Builder.create(this, "RegistryK8sCache")
                .ecrRepositoryPrefix("registry-k8s-io")
                .upstreamRegistryUrl("registry.k8s.io")
                .build();

        CfnPullThroughCacheRule.Builder.create(this, "QuayCache")
                .ecrRepositoryPrefix("quay-io")
                .upstreamRegistryUrl("quay.io")
                .build();
    }

    // ── S3 Gateway Endpoint ───────────────────────────────────────────────────

    private void createS3Endpoint(String vpcId, String publicRtId, String privateRtId, String region) {
        CfnVPCEndpoint.Builder.create(this, "S3Endpoint")
                .vpcId(vpcId)
                .serviceName("com.amazonaws." + region + ".s3")
                .vpcEndpointType("Gateway")
                .routeTableIds(List.of(publicRtId, privateRtId))
                .build();
    }

    // ── Shared Launch Templates ───────────────────────────────────────────────

    private record LtConfig(String arch, boolean spot) {
        String key()  { return (spot ? "spot" : "ondemand") + "-" + arch; }
        String mode() { return spot ? "spot" : "ondemand"; }
        String instanceType(String arm64Type, String x86Type) {
            return arch.equals("arm64") ? arm64Type : x86Type;
        }
    }

    private void createLaunchTemplates(String projectName, String instanceTypeArm64,
                                       String instanceTypeX86_64, Number diskSizeGb, String region) {
        List<LtConfig> configs = List.of(
                new LtConfig("arm64",  true),
                new LtConfig("arm64",  false),
                new LtConfig("x86_64", true),
                new LtConfig("x86_64", false)
        );

        for (LtConfig cfg : configs) {
            String ltName = projectName + "-" + cfg.key() + "-" + region;

            var ltDataBuilder = CfnLaunchTemplate.LaunchTemplateDataProperty.builder()
                    .instanceType(cfg.instanceType(instanceTypeArm64, instanceTypeX86_64))
                    .metadataOptions(CfnLaunchTemplate.MetadataOptionsProperty.builder()
                            .httpTokens("required")
                            .httpPutResponseHopLimit(2)
                            .build())
                    .blockDeviceMappings(List.of(
                            CfnLaunchTemplate.BlockDeviceMappingProperty.builder()
                                    .deviceName("/dev/xvda")
                                    .ebs(CfnLaunchTemplate.EbsProperty.builder()
                                            .volumeType("gp3")
                                            .volumeSize(diskSizeGb)
                                            .deleteOnTermination(true)
                                            .encrypted(true)
                                            .build())
                                    .build(),
                            CfnLaunchTemplate.BlockDeviceMappingProperty.builder()
                                    .deviceName("/dev/sdf")
                                    .ebs(CfnLaunchTemplate.EbsProperty.builder()
                                            .volumeType("gp3")
                                            .volumeSize(20)
                                            .deleteOnTermination(true)
                                            .encrypted(true)
                                            .build())
                                    .build()))
                    .tagSpecifications(List.of(
                            CfnLaunchTemplate.TagSpecificationProperty.builder()
                                    .resourceType("instance")
                                    .tags(List.of(
                                            tag("Platform", "express-compute"),
                                            tag("Arch", cfg.arch()),
                                            tag("ManagedBy", "Karpenter")))
                                    .build(),
                            CfnLaunchTemplate.TagSpecificationProperty.builder()
                                    .resourceType("volume")
                                    .tags(List.of(
                                            tag("Platform", "express-compute"),
                                            tag("ManagedBy", "CDK")))
                                    .build()));

            if (cfg.spot()) {
                ltDataBuilder
                        .instanceMarketOptions(CfnLaunchTemplate.InstanceMarketOptionsProperty.builder()
                                .marketType("spot")
                                .spotOptions(CfnLaunchTemplate.SpotOptionsProperty.builder()
                                        .spotInstanceType("persistent")
                                        .instanceInterruptionBehavior("hibernate")
                                        .build())
                                .build())
                        .hibernationOptions(CfnLaunchTemplate.HibernationOptionsProperty.builder()
                                .configured(true)
                                .build());
            }

            CfnLaunchTemplate lt = CfnLaunchTemplate.Builder.create(this, "Lt-" + cfg.key())
                    .launchTemplateName(ltName)
                    .launchTemplateData(ltDataBuilder.build())
                    .tagSpecifications(List.of(
                            CfnLaunchTemplate.LaunchTemplateTagSpecificationProperty.builder()
                                    .resourceType("launch-template")
                                    .tags(List.of(
                                            tag("Name", ltName),
                                            tag("Platform", "express-compute"),
                                            tag("Arch", cfg.arch()),
                                            tag("Mode", cfg.spot() ? "spot" : "on-demand"),
                                            tag("ManagedBy", "CDK")))
                                    .build()))
                    .build();

            StringParameter.Builder.create(this, "SsmLtEksD-" + cfg.key())
                    .parameterName("/express-compute/infra/launch-template/eks-d/" + cfg.arch() + "/" + cfg.mode())
                    .stringValue(lt.getRef())
                    .description("EKS-D launch template ID — " + cfg.key())
                    .build();
        }
    }

    // ── k3s-Xpress Launch Templates ──────────────────────────────────────────

    private void createK3sLaunchTemplates(String projectName, String instanceTypeArm64,
                                           String instanceTypeX86_64, Number rootDiskSizeGb,
                                           Number dataDiskSizeGb, String region) {
        List<LtConfig> configs = List.of(
                new LtConfig("arm64",  true),
                new LtConfig("arm64",  false),
                new LtConfig("x86_64", true),
                new LtConfig("x86_64", false)
        );

        for (LtConfig cfg : configs) {
            String ltName = projectName + "-k3s-" + cfg.key() + "-" + region;

            var ltDataBuilder = CfnLaunchTemplate.LaunchTemplateDataProperty.builder()
                    .instanceType(cfg.instanceType(instanceTypeArm64, instanceTypeX86_64))
                    .metadataOptions(CfnLaunchTemplate.MetadataOptionsProperty.builder()
                            .httpTokens("required")
                            .httpPutResponseHopLimit(2)
                            .build())
                    .blockDeviceMappings(List.of(
                            CfnLaunchTemplate.BlockDeviceMappingProperty.builder()
                                    .deviceName("/dev/xvda")
                                    .ebs(CfnLaunchTemplate.EbsProperty.builder()
                                            .volumeType("gp3")
                                            .volumeSize(rootDiskSizeGb)
                                            .deleteOnTermination(true)
                                            .encrypted(true)
                                            .build())
                                    .build(),
                            CfnLaunchTemplate.BlockDeviceMappingProperty.builder()
                                    .deviceName("/dev/sdf")
                                    .ebs(CfnLaunchTemplate.EbsProperty.builder()
                                            .volumeType("gp3")
                                            .volumeSize(dataDiskSizeGb)
                                            .deleteOnTermination(true)
                                            .encrypted(true)
                                            .build())
                                    .build()))
                    .tagSpecifications(List.of(
                            CfnLaunchTemplate.TagSpecificationProperty.builder()
                                    .resourceType("instance")
                                    .tags(List.of(
                                            tag("Platform", "k3s-xpress"),
                                            tag("Distribution", "k3s"),
                                            tag("Arch", cfg.arch()),
                                            tag("ManagedBy", "Karpenter")))
                                    .build(),
                            CfnLaunchTemplate.TagSpecificationProperty.builder()
                                    .resourceType("volume")
                                    .tags(List.of(
                                            tag("Platform", "k3s-xpress"),
                                            tag("ManagedBy", "CDK")))
                                    .build()));

            if (cfg.spot()) {
                ltDataBuilder
                        .instanceMarketOptions(CfnLaunchTemplate.InstanceMarketOptionsProperty.builder()
                                .marketType("spot")
                                .spotOptions(CfnLaunchTemplate.SpotOptionsProperty.builder()
                                        .spotInstanceType("persistent")
                                        .instanceInterruptionBehavior("hibernate")
                                        .build())
                                .build())
                        .hibernationOptions(CfnLaunchTemplate.HibernationOptionsProperty.builder()
                                .configured(true)
                                .build());
            }

            CfnLaunchTemplate lt = CfnLaunchTemplate.Builder.create(this, "K3sLt-" + cfg.key())
                    .launchTemplateName(ltName)
                    .launchTemplateData(ltDataBuilder.build())
                    .tagSpecifications(List.of(
                            CfnLaunchTemplate.LaunchTemplateTagSpecificationProperty.builder()
                                    .resourceType("launch-template")
                                    .tags(List.of(
                                            tag("Name", ltName),
                                            tag("Platform", "k3s-xpress"),
                                            tag("Distribution", "k3s"),
                                            tag("Arch", cfg.arch()),
                                            tag("Mode", cfg.spot() ? "spot" : "on-demand"),
                                            tag("ManagedBy", "CDK")))
                                    .build()))
                    .build();

            StringParameter.Builder.create(this, "K3sSsmLt-" + cfg.key())
                    .parameterName("/express-compute/infra/launch-template/k3s/" + cfg.arch() + "/" + cfg.mode())
                    .stringValue(lt.getRef())
                    .description("k3s-Xpress launch template ID — " + cfg.key())
                    .build();
        }
    }

    // ── Network SSM Parameters ────────────────────────────────────────────────

    private void createNetworkSsmParams(Networking networking, String enableNatGatewayValue,
                                        String publicSubnetPoolCidr, String privateSubnetPoolCidr,
                                        String tenantSubnetPrefix, String enableAccessVpcPeering,
                                        String accessVpcCidr) {
        StringParameter.Builder.create(this, "SsmVpcId")
                .parameterName("/express-compute/infra/network/vpc-id")
                .stringValue(networking.vpcId())
                .description("Express Compute shared VPC ID")
                .build();

        StringParameter.Builder.create(this, "SsmVpcCidr")
                .parameterName("/express-compute/infra/network/vpc-cidr")
                .stringValue(networking.vpcCidr())
                .description("Express Compute shared VPC CIDR")
                .build();

        StringParameter.Builder.create(this, "SsmTenantPublicSubnetPool")
                .parameterName("/express-compute/infra/network/tenant-public-subnet-pool-cidr")
                .stringValue(publicSubnetPoolCidr)
                .description("CIDR pool for dynamically allocated tenant public subnets")
                .build();

        StringParameter.Builder.create(this, "SsmTenantPrivateSubnetPool")
                .parameterName("/express-compute/infra/network/tenant-private-subnet-pool-cidr")
                .stringValue(privateSubnetPoolCidr)
                .description("CIDR pool for dynamically allocated tenant private subnets")
                .build();

        StringParameter.Builder.create(this, "SsmTenantSubnetPrefix")
                .parameterName("/express-compute/infra/network/tenant-subnet-prefix")
                .stringValue(tenantSubnetPrefix)
                .description("Prefix length for dynamically allocated tenant subnets")
                .build();

        StringParameter.Builder.create(this, "SsmAccessVpcPeeringEnabled")
                .parameterName("/express-compute/infra/network/access-vpc-peering-enabled")
                .stringValue(enableAccessVpcPeering)
                .description("Whether same-account Access VPC peering is enabled")
                .build();

        StringParameter.Builder.create(this, "SsmAccessVpcCidr")
                .parameterName("/express-compute/infra/network/access-vpc-cidr")
                .stringValue(accessVpcCidr)
                .description("CIDR of the optional peered Access VPC; 0.0.0.0/32 when disabled")
                .build();

        StringParameter.Builder.create(this, "SsmNatGatewayEnabled")
                .parameterName("/express-compute/infra/network/nat-gateway-enabled")
                .stringValue(enableNatGatewayValue)
                .description("Express Compute shared VPC — NAT gateway enabled flag")
                .build();
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private static CfnTag tag(String key, String value) {
        return CfnTag.builder().key(key).value(value).build();
    }
}
