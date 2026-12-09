/*
 * Copyright (c) 2026 Institute of Computing Technology, Chinese Academy of Sciences
 * SPDX-License-Identifier: MulanPSL-2.0
 *
 * Dayan is licensed under the Mulan PSL v2.
 * You can use this software according to the terms and conditions of the Mulan PSL v2.
 * You may obtain a copy of Mulan PSL v2 at:
 *
 *     http://license.coscl.org.cn/MulanPSL2
 *
 * THIS SOFTWARE IS PROVIDED ON AN "AS IS" BASIS, WITHOUT WARRANTIES OF ANY KIND,
 * EITHER EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO NON-INFRINGEMENT,
 * MERCHANTABILITY OR FIT FOR A PARTICULAR PURPOSE.
 * See the Mulan PSL v2 for more details.
 */

package dayan.rvtsoc.devices.pmu

import chisel3._
import chisel3.util._

import rvtng.utils.RVTPerfEvent

import freechips.rocketchip.amba.axi4.AXI4Parameters
import freechips.rocketchip.util.{
  AsyncResetSynchronizerShiftReg,
  ElaborationArtefacts
}

import xs.infra.axi.{AxiBundle, AxiParams, AWFlit, WFlit}

object PerformanceCounterUnit {
  val EventsPerCore = 1024
  val CounterWidth = 64
  val IncrementWidth = 8
  val UramBankCount = 32
  val EventIndexWidth = log2Ceil(EventsPerCore)
  val HartCycleEventId = EventsPerCore - 2
  private[pmu] val SnapshotSettleCycles = 3

  private[pmu] val lockReadConstraints: String =
    """# The snapshot handshake settles Lock before permitting any read.
       |# Time the register path within one Uncore period, independent of clock phase.
       |set pmu_target_clock_pins [get_pins -hierarchical -quiet */targetClock]
       |set pmu_target_clocks [get_clocks -quiet -of_objects $pmu_target_clock_pins]
       |if {[sizeof_collection $pmu_target_clocks] != 1} {
       |  error "PMU constraint expected exactly one target clock"
       |}
       |
       |set pmu_lock_regs [get_cells -hierarchical -quiet -filter {full_name =~ */async_lock_counter_* && is_sequential == true}]
       |set pmu_read_regs [get_cells -hierarchical -quiet -filter {full_name =~ */target_read_data* && is_sequential == true}]
       |if {[sizeof_collection $pmu_lock_regs] == 0} {
       |  error "PMU constraint did not match any async_lock_counter_* registers"
       |}
       |if {[sizeof_collection $pmu_read_regs] == 0} {
       |  error "PMU constraint did not match any target_read_data registers"
       |}
       |
       |set pmu_target_period [get_attribute $pmu_target_clocks period]
       |set_max_delay $pmu_target_period -ignore_clock_latency -from $pmu_lock_regs -to $pmu_read_regs
       |set_min_delay 0 -ignore_clock_latency -from $pmu_lock_regs -to $pmu_read_regs
       |""".stripMargin

  def controlAddress(nCores: Int): Int = {
    require(nCores > 0, s"nCores must be positive, got $nCores")
    (nCores * EventsPerCore - 1) * (CounterWidth / 8)
  }

  def address(coreId: Int, eventId: Int): Int = {
    require(coreId >= 0, s"coreId must be non-negative, got $coreId")
    require(
      eventId >= 0 && eventId < EventsPerCore,
      s"eventId must be in [0, $EventsPerCore), got $eventId"
    )
    coreId * EventsPerCore + eventId
  }

  def localEventAddresses(nCores: Int, nExtPorts: Int): Seq[Seq[Int]] = {
    require(nCores > 0, s"nCores must be positive, got $nCores")
    require(nExtPorts > 0, s"nExtPorts must be positive, got $nExtPorts")

    val coreEventCount =
      3 + RVTPerfEvent.vecGroupPerfNames.size + 2 * UramBankCount + 3
    require(
      coreEventCount + 2 * nExtPorts <= HartCycleEventId,
      "PMU events must not overlap the reserved Hart cycle counter"
    )
    val coreAddresses = (0 until nCores).map { core =>
      (0 until coreEventCount).map(address(core, _))
    }
    val uncoreAddresses = (0 until 2 * nExtPorts).map { event =>
      address(0, coreEventCount + event)
    }
    val cycleAddresses = (0 until nCores).map { core =>
      Seq(address(core, HartCycleEventId))
    }
    (coreAddresses :+ uncoreAddresses) ++ cycleAddresses
  }

  private def rvtPerfEventLeaves(event: RVTPerfEvent): Seq[(String, UInt)] =
    Seq(
      "matExecEvent" -> event.matExecEvent.asUInt,
      "memoryReadEvent" -> event.memoryReadEvent.asUInt,
      "memoryWriteEvent" -> event.memoryWriteEvent.asUInt
    ) ++ RVTPerfEvent.vecGroupPerfNames.map { name =>
      name -> event.elements(name).asUInt
    } ++
      (0 until UramBankCount).map { bank =>
        s"uramBankRd$bank" -> event.elements(s"uramBankRd$bank").asUInt
      } ++
      (0 until UramBankCount).map { bank =>
        s"uramBankWr$bank" -> event.elements(s"uramBankWr$bank").asUInt
      }

  private[rvtsoc] def coreEventLeaves(
      event: ClusterPerformanceEvent
  ): Seq[(String, UInt)] =
    rvtPerfEventLeaves(event.core).map { case (name, value) =>
      s"core_$name" -> value
    } ++ Seq(
      "scalarCommit" -> event.scalarCommit,
      "axiSlave_readBeat" -> event.axiSlave.read.asUInt,
      "axiSlave_writeBeat" -> event.axiSlave.write.asUInt
    )

  private[rvtsoc] def uncoreEventLeaves(
      event: ClusterPerformanceEvent
  ): Seq[(String, UInt)] =
    event.axiMasters.zipWithIndex.flatMap { case (master, port) =>
      Seq(
        s"axiMaster${port}_readBeat" -> master.read.asUInt,
        s"axiMaster${port}_writeBeat" -> master.write.asUInt
      )
    }

  private def clusterPerformanceEventLeaves(
      event: ClusterPerformanceEvent
  ): Seq[(String, UInt)] =
    coreEventLeaves(event) ++ uncoreEventLeaves(event)

  private[pmu] def eventLeaves(data: Data): Seq[(String, UInt)] =
    eventLeaves(data, Seq.empty)

  private[pmu] def eventLeafNames(data: Data): Seq[String] =
    eventLeafNames(data, Seq.empty)

  private def eventLeaves(data: Data, path: Seq[String]): Seq[(String, UInt)] =
    data match {
      case event: ClusterPerformanceEvent if path.isEmpty =>
        clusterPerformanceEventLeaves(event)

      case event: RVTPerfEvent if path.isEmpty =>
        rvtPerfEventLeaves(event)

      case bool: Bool =>
        Seq(path.mkString("_") -> Mux(bool, 1.U(1.W), 0.U(1.W)))

      case uint: UInt =>
        Seq(path.mkString("_") -> uint)

      case record: Record =>
        record.elements.toSeq.reverse.flatMap { case (name, element) =>
          eventLeaves(element, path :+ name)
        }

      case vec: Vec[_] =>
        vec.zipWithIndex.flatMap { case (element, index) =>
          eventLeaves(element, path :+ index.toString)
        }

      case other =>
        val field = if (path.isEmpty) "<root>" else path.mkString(".")
        throw new IllegalArgumentException(
          s"PMU event field $field must be Bool or UInt, got ${other.getClass.getSimpleName}"
        )
    }

  private def eventLeafNames(data: Data, path: Seq[String]): Seq[String] =
    data match {
      case _: ClusterPerformanceEvent if path.isEmpty =>
        clusterPerformanceEventLeaves(
          data.asInstanceOf[ClusterPerformanceEvent]
        ).map(_._1)

      case _: RVTPerfEvent if path.isEmpty =>
        rvtPerfEventLeaves(data.asInstanceOf[RVTPerfEvent]).map(_._1)

      case _: Bool =>
        Seq(path.mkString("_"))

      case _: UInt =>
        Seq(path.mkString("_"))

      case record: Record =>
        record.elements.toSeq.reverse.flatMap { case (name, element) =>
          eventLeafNames(element, path :+ name)
        }

      case vec: Vec[_] =>
        vec.zipWithIndex.flatMap { case (element, index) =>
          eventLeafNames(element, path :+ index.toString)
        }

      case other =>
        val field = if (path.isEmpty) "<root>" else path.mkString(".")
        throw new IllegalArgumentException(
          s"PMU event field $field must be Bool or UInt, got ${other.getClass.getSimpleName}"
        )
    }
}

class AxiBeatEvent extends Bundle {
  val read = Bool()
  val write = Bool()
}

class ClusterPerformanceEvent(val nExtPorts: Int) extends Bundle {
  require(nExtPorts > 0, s"nExtPorts must be positive, got $nExtPorts")

  val core = new RVTPerfEvent
  val scalarCommit = UInt(2.W)
  val axiSlave = new AxiBeatEvent
  val axiMasters = Vec(nExtPorts, new AxiBeatEvent)
}

class PMULocalReadIO extends Bundle {
  import PerformanceCounterUnit._

  val req = Decoupled(UInt(EventIndexWidth.W))
  val resp = Flipped(Decoupled(UInt(CounterWidth.W)))
}

class PerformanceCounterIO(localCounterCount: Int, axiParams: AxiParams)
    extends Bundle {
  val axi = Flipped(new AxiBundle(axiParams))
  val update = Output(Bool())
  val localAcks = Input(Vec(localCounterCount, Bool()))
  val localFaults = Input(Vec(localCounterCount, Bool()))
  val localReads = Vec(localCounterCount, new PMULocalReadIO)
}

object PMULocalCounter {
  import PerformanceCounterUnit._

  private def fitIncrement(value: UInt): UInt = {
    if (value.getWidth < IncrementWidth) {
      Cat(0.U((IncrementWidth - value.getWidth).W), value)
    } else if (value.getWidth == IncrementWidth) {
      value
    } else {
      val maxIncrement = ((BigInt(1) << IncrementWidth) - 1).U
      Mux(
        value > maxIncrement,
        maxIncrement(IncrementWidth - 1, 0),
        value(IncrementWidth - 1, 0)
      )
    }
  }

  def packIncrements(events: Seq[UInt]): UInt = {
    require(events.nonEmpty, "a PMU local counter needs at least one event")
    Cat(events.reverse.map(fitIncrement))
  }
}

class PMULocalCounter(
    sourceName: String,
    eventAddresses: Seq[Int],
    dpiResetOwner: Boolean = false,
    emitDpi: Boolean = true,
    segmentedIncrement: Boolean = false
) extends HasExtModuleInline {
  import PerformanceCounterUnit._

  require(sourceName.nonEmpty, "PMU source name must not be empty")
  require(
    eventAddresses.nonEmpty,
    "a PMU local counter needs at least one event"
  )
  require(
    eventAddresses.forall(_ >= 0),
    "PMU event addresses must be non-negative"
  )
  require(
    eventAddresses.distinct.size == eventAddresses.size,
    s"PMU event addresses must be unique: ${eventAddresses.mkString(", ")}"
  )

  private val dpiCoreId = eventAddresses.head / EventsPerCore
  private val dpiEventBase = eventAddresses.head % EventsPerCore
  require(
    eventAddresses.zipWithIndex.forall { case (address, index) =>
      address / EventsPerCore == dpiCoreId &&
      address % EventsPerCore == dpiEventBase + index
    },
    "a PMU local counter must contain one contiguous event range within one core slot"
  )

  private val eventCount = eventAddresses.size
  private val incrementBits = eventCount * IncrementWidth
  private val safeSourceName = sourceName.replaceAll("[^A-Za-z0-9_]", "_")
  private val moduleName = s"${xs.utils.GlobalData.prefix}PMULocalCounter_${safeSourceName}"

  override def desiredName: String = moduleName

  val clock = IO(Input(Clock()))
  val reset = IO(Input(AsyncReset()))
  val update = IO(Input(Bool()))
  val increments = IO(Input(UInt(incrementBits.W)))
  val updateAck = IO(Output(Bool()))
  val snapshotFault = IO(Output(Bool()))
  val targetClock = IO(Input(Clock()))
  val targetReset = IO(Input(AsyncReset()))
  val readReqValid = IO(Input(Bool()))
  val readReqReady = IO(Output(Bool()))
  val readReqIndex = IO(Input(UInt(EventIndexWidth.W)))
  val readRespValid = IO(Output(Bool()))
  val readRespReady = IO(Input(Bool()))
  val readRespBits = IO(Output(UInt(CounterWidth.W)))

  private def signalName(prefix: String, address: Int): String =
    f"${prefix}_${address}%04d"

  private val counterDeclarations = eventAddresses
    .map { address =>
      s"  logic [${CounterWidth - 1}:0] ${signalName("live_counter", address)};\n" +
        s"  logic [${CounterWidth - 1}:0] ${signalName("async_lock_counter", address)};" +
        (if (segmentedIncrement) s"\n  wire [8:0] ${signalName("low_sum", address)};" else "")
    }
    .mkString("\n")
  private val resetAssignments = eventAddresses
    .flatMap { address =>
      Seq(s"      ${signalName("live_counter", address)} <= '0;")
    }
    .mkString("\n")
  private val lockResetAssignments = eventAddresses
    .map(address => s"      ${signalName("async_lock_counter", address)} <= '0;")
    .mkString("\n")
  private val liveAssignments = eventAddresses.zipWithIndex
    .map { case (address, index) =>
      val live = signalName("live_counter", address)
      if (!segmentedIncrement) {
        s"      $live <= $live + {{${CounterWidth - IncrementWidth}{1'b0}}, increments[${index * IncrementWidth} +: ${IncrementWidth}]};"
      } else {
        // The 8-bit event creates one low-byte carry. Upper bytes increment
        // independently using a reduction of the intervening old bits; there
        // is no serial 64-bit carry chain and snapshots retain exact semantics.
        val lowSum = signalName("low_sum", address)
        (Seq(s"      $live[7:0] <= $lowSum[7:0];") ++
          (8 until CounterWidth by 8).map { low =>
            val carry = if (low == 8) s"$lowSum[8]"
              else s"($lowSum[8] & (&$live[${low - 1}:8]))"
            s"      $live[${low + 7}:$low] <= $live[${low + 7}:$low] + {7'b0, $carry};"
          }).mkString("\n")
      }
    }
    .mkString("\n")
  private val lowSumAssignments = if (!segmentedIncrement) "" else
    eventAddresses.zipWithIndex.map { case (address, index) =>
      s"  assign ${signalName("low_sum", address)} = {1'b0, ${signalName("live_counter", address)}[7:0]} + {1'b0, increments[${index * IncrementWidth} +: ${IncrementWidth}]};"
    }.mkString("\n")
  private val lockAssignments = eventAddresses
    .map { address =>
      s"      ${signalName("async_lock_counter", address)} <= ${signalName("live_counter", address)};"
    }
    .mkString("\n")
  private val readMuxCases = eventAddresses.zipWithIndex
    .map { case (address, index) =>
      s"        ${EventIndexWidth}'d${index}: target_read_data <= ${signalName("async_lock_counter", address)};"
    }
    .mkString("\n")
  private val dpiReset = if (dpiResetOwner) "      npu_pmu_reset();" else ""
  private val dpiImplementation =
    if (!emitDpi) ""
    else
      s"""
         |`ifdef DYPMUDPI
         |  import "DPI-C" function void npu_pmu_event(
         |    input int core_id,
         |    input int event_id,
         |    input byte increment
         |  );
         |  import "DPI-C" function void npu_pmu_reset();
         |
         |  always @(posedge clock) begin
         |    if (live_reset) begin
         |${dpiReset}
         |    end else begin
         |      for (int evt = 0; evt < ${eventCount}; evt = evt + 1) begin
         |        byte inc;
         |        inc = increments[evt * ${IncrementWidth} +: ${IncrementWidth}];
         |        if (inc != 0) begin
         |          npu_pmu_event(${dpiCoreId}, ${dpiEventBase} + evt, inc);
         |        end
         |      end
         |    end
         |  end
         |`endif
         |""".stripMargin

  setInline(
    s"${moduleName}.sv",
    s"""
      |module ${moduleName} (
      |  input  logic clock,
      |  input  logic reset,
      |  input  logic update,
      |  input  logic [${incrementBits - 1}:0] increments,
      |  output logic updateAck,
      |  output logic snapshotFault,
      |  input  logic targetClock,
      |  input  logic targetReset,
      |  input  logic readReqValid,
      |  output logic readReqReady,
      |  input  logic [${EventIndexWidth - 1}:0] readReqIndex,
      |  output logic readRespValid,
      |  input  logic readRespReady,
      |  output logic [${CounterWidth - 1}:0] readRespBits
      |);
      |  (* ASYNC_REG = "TRUE" *) logic update_meta;
      |  (* ASYNC_REG = "TRUE" *) logic update_sync;
      |  logic update_sync_d;
      |  // Live counters follow core reset. The mailbox also follows uncore
      |  // reset so a restarted controller cannot accept an old high ack.
      |  (* ASYNC_REG = "TRUE" *) logic [2:0] live_reset_pipe;
      |  (* ASYNC_REG = "TRUE" *) logic [2:0] mailbox_reset_pipe;
      |  (* ASYNC_REG = "TRUE" *) logic [2:0] lock_reset_pipe;
      |  // A low request asynchronously cancels the previous handshake, even
      |  // when this clock is stopped. Release is synchronized on the next
      |  // request, so a timed-out request cannot acknowledge a later one.
      |  wire mailbox_reset_in = reset | targetReset | ~update;
      |  wire live_reset = live_reset_pipe[2];
      |  wire mailbox_reset = mailbox_reset_pipe[2];
      |  wire lock_reset = lock_reset_pipe[2];
      |  // Stretch even a short core reset into the target domain, retaining
      |  // the fault throughout an active snapshot. The controller synchronizes
      |  // this async assertion and checks it before reporting success.
      |  wire fault_reset = reset | targetReset;
      |  always_ff @(posedge targetClock or posedge fault_reset)
      |    if (fault_reset) snapshotFault <= 1'b1;
      |    else if (!update) snapshotFault <= 1'b0;
      |  always_ff @(posedge clock or posedge reset)
      |    if (reset) live_reset_pipe <= '1;
      |    else live_reset_pipe <= {live_reset_pipe[1:0], 1'b0};
      |  always_ff @(posedge clock or posedge mailbox_reset_in)
      |    if (mailbox_reset_in) mailbox_reset_pipe <= '1;
      |    else mailbox_reset_pipe <= {mailbox_reset_pipe[1:0], 1'b0};
      |  always_ff @(posedge clock or posedge targetReset)
      |    if (targetReset) lock_reset_pipe <= '1;
      |    else lock_reset_pipe <= {lock_reset_pipe[1:0], 1'b0};
      |  logic target_read_valid;
      |  logic [${CounterWidth - 1}:0] target_read_data;
      |
      |${counterDeclarations}
      |${lowSumAssignments}
      |
      |  assign updateAck = update_sync_d;
      |  assign readReqReady = !target_read_valid;
      |  assign readRespValid = target_read_valid;
      |  assign readRespBits = target_read_data;
      |
      |  always_ff @(posedge clock or posedge mailbox_reset) begin
      |    if (mailbox_reset) begin
      |      update_meta <= 1'b0;
      |      update_sync <= 1'b0;
      |      update_sync_d <= 1'b0;
      |    end else begin
      |      update_meta <= update;
      |      update_sync <= update_meta;
      |      update_sync_d <= update_sync;
      |    end
      |  end
      |
      |  always_ff @(posedge clock or posedge live_reset) begin
      |    if (live_reset) begin
      |${resetAssignments}
      |    end else begin
      |${liveAssignments}
      |    end
      |  end
      |
      |  // Core reset must not tear a Lock read in the target domain. Retain
      |  // the last snapshot until a new snapshot; only target reset clears it.
      |  // mailbox_reset gates writes through synchronous reset release.
      |  always_ff @(posedge clock or posedge lock_reset) begin
      |    if (lock_reset) begin
      |${lockResetAssignments}
      |    end else if (!mailbox_reset && update_sync && !update_sync_d) begin
      |${lockAssignments}
      |    end
      |  end
      |
      |  // The controller accepts reads only after the Lock bank has settled.
      |  // The request handshake directly captures the selected value in Uncore.
      |  always_ff @(posedge targetClock or posedge targetReset) begin
      |    if (targetReset) begin
      |      target_read_valid <= 1'b0;
      |      target_read_data <= '0;
      |    end else if (readReqValid && readReqReady) begin
      |      case (readReqIndex)
      |${readMuxCases}
      |        default: target_read_data <= '0;
      |      endcase
      |      target_read_valid <= 1'b1;
      |    end else if (readRespReady) begin
      |      target_read_valid <= 1'b0;
      |    end
      |  end
      |
      |${dpiImplementation}
      |endmodule
      |""".stripMargin
  )
}

/** Single-outstanding AXI4 target for the PCU register aperture.
  *
  * Counter accesses are single-beat transfers of at most one 64-bit counter.
  * AW and W are buffered independently so either channel may arrive first.
  */
class PerformanceCounter(
    nCores: Int,
    localEventAddresses: Seq[Seq[Int]],
    baseAddress: BigInt,
    axiParams: AxiParams,
    snapshotTimeoutCycles: Int = 4096
) extends Module {
  import PerformanceCounterUnit._

  require(snapshotTimeoutCycles >= 8)
  require(nCores > 0, s"nCores must be positive, got $nCores")
  require(localEventAddresses.nonEmpty, "PMU needs at least one local counter")
  require(
    localEventAddresses.forall(_.nonEmpty),
    "every PMU local counter needs at least one event"
  )
  require(
    localEventAddresses.forall { addresses =>
      addresses.zipWithIndex.forall { case (address, index) =>
        address == addresses.head + index
      }
    },
    "each PMU local counter must own one contiguous event range"
  )
  private val eventAddresses = localEventAddresses.flatten
  require(
    eventAddresses.distinct.size == eventAddresses.size,
    s"PMU event addresses must be unique: ${eventAddresses.mkString(", ")}"
  )
  require(
    axiParams.dataBits == CounterWidth,
    s"PMU AXI data width must be $CounterWidth bits, got ${axiParams.dataBits}"
  )
  require(
    baseAddress >= 0 && baseAddress < (BigInt(1) << axiParams.addrBits),
    s"PMU base address 0x${baseAddress.toString(16)} does not fit in ${axiParams.addrBits} bits"
  )

  if (!ElaborationArtefacts.contains("pmu-hold-paths.sdc")) {
    ElaborationArtefacts.add(
      "pmu-hold-paths.sdc",
      lockReadConstraints
    )
  }

  private val addressSlots = nCores * EventsPerCore
  private val controlSlot = addressSlots - 1
  private val counterBytes = CounterWidth / 8
  private val localCounterCount = localEventAddresses.size
  require(
    (baseAddress % counterBytes) == 0,
    s"PMU base address 0x${baseAddress.toString(16)} must be $counterBytes-byte aligned"
  )
  require(
    baseAddress + addressSlots * counterBytes <=
      (BigInt(1) << axiParams.addrBits),
    s"PMU address range does not fit in ${axiParams.addrBits} AXI address bits"
  )
  require(
    eventAddresses.forall(address => address >= 0 && address < controlSlot),
    s"PMU event addresses must be below reserved control slot $controlSlot"
  )

  val io = IO(new PerformanceCounterIO(localCounterCount, axiParams))
  val axi = io.axi

  val syncedAcks = VecInit(io.localAcks.zipWithIndex.map { case (ack, index) =>
    AsyncResetSynchronizerShiftReg(
      ack,
      sync = 2,
      name = Some(s"pmu_local_ack_${index}_sync")
    )
  })
  val syncedFaults = VecInit(io.localFaults.zipWithIndex.map { case (fault, index) =>
    AsyncResetSynchronizerShiftReg(
      fault,
      sync = 2,
      name = Some(s"pmu_local_fault_${index}_sync")
    )
  })
  val anyFault = syncedFaults.asUInt.orR
  val allAcksHigh = syncedAcks.asUInt.andR
  val allAcksLow = !syncedAcks.asUInt.orR

  val idle :: waitForRead :: rearm :: waitForHigh :: waitForLow :: settleSnapshot :: sendReadResponse :: sendWriteResponse :: Nil =
    Enum(8)
  val state = RegInit(idle)
  val updateRequest = RegInit(false.B)
  io.update := updateRequest
  val settleCycles = RegInit(0.U(log2Ceil(SnapshotSettleCycles).W))
  val snapshotTimer = RegInit(0.U(log2Ceil(snapshotTimeoutCycles).W))
  // Reset initializes all Lock banks to zero. A failed snapshot invalidates
  // reads until an entire new low/high/low handshake succeeds.
  val snapshotValid = RegInit(true.B)
  val responseError = RegInit(false.B)

  val responseId = Reg(UInt(axiParams.idBits.W))
  val responseUser = Reg(UInt(axiParams.userBits.W))
  val responseData = Reg(UInt(CounterWidth.W))
  val activeLocal = Reg(UInt(log2Ceil(localCounterCount).max(1).W))

  val awPending = RegInit(false.B)
  val awReg = Reg(new AWFlit(axiParams))
  val wPending = RegInit(false.B)
  val wReg = Reg(new WFlit(axiParams))

  axi.aw.ready := state === idle && !awPending
  axi.w.ready := state === idle && !wPending

  val awAvailable = awPending || axi.aw.fire
  val wAvailable = wPending || axi.w.fire
  val startWrite = state === idle && awAvailable && wAvailable
  val writeAddress = Mux(awPending, awReg.addr, axi.aw.bits.addr)
  val writeId = Mux(awPending, awReg.id, axi.aw.bits.id)
  val writeUser = Mux(awPending, awReg.user, axi.aw.bits.user)
  val writeData = Mux(wPending, wReg.data, axi.w.bits.data)
  val writeStrobe = Mux(wPending, wReg.strb, axi.w.bits.strb)

  when(axi.aw.fire) {
    assert(axi.aw.bits.len === 0.U, "PMU AXI writes must be single-beat")
    assert(
      axi.aw.bits.size <= log2Ceil(counterBytes).U,
      s"PMU AXI writes must not exceed $counterBytes bytes"
    )
    awReg := axi.aw.bits
    awPending := true.B
  }
  when(axi.w.fire) {
    assert(axi.w.bits._last, "PMU AXI writes must be single-beat")
    wReg := axi.w.bits
    wPending := true.B
  }
  when(startWrite) {
    awPending := false.B
    wPending := false.B
  }

  val noWritePending =
    !awPending && !wPending && !axi.aw.valid && !axi.w.valid
  val readSlotAddress = axi.ar.bits.addr >> log2Ceil(counterBytes)
  val localBaseSlots = localEventAddresses.map { addresses =>
    (baseAddress / counterBytes) + addresses.head
  }
  val localHits = VecInit(localEventAddresses.map { addresses =>
    val base = (baseAddress / counterBytes) + addresses.head
    readSlotAddress >= base.U &&
    readSlotAddress < (base + addresses.size).U
  })
  val eventHit = localHits.asUInt.orR
  val readControlHit =
    readSlotAddress ===
      ((baseAddress + controlAddress(nCores)) / counterBytes).U
  val localReadIndices = VecInit(localBaseSlots.map { base =>
    (readSlotAddress - base.U)(EventIndexWidth - 1, 0)
  })

  io.localReads.zipWithIndex.foreach { case (local, index) =>
    local.req.valid :=
      state === idle && noWritePending && axi.ar.valid && localHits(index) && snapshotValid
    local.req.bits := localReadIndices(index)
    local.resp.ready :=
      state === waitForRead && activeLocal === index.U && axi.r.ready
  }

  val selectedReqReady = Mux1H(
    localHits.zip(io.localReads).map { case (hit, local) =>
      hit -> local.req.ready
    }
  )
  val selectedRespValid = Mux1H(
    io.localReads.zipWithIndex.map { case (local, index) =>
      (activeLocal === index.U) -> local.resp.valid
    }
  )
  val selectedRespData = Mux1H(
    io.localReads.zipWithIndex.map { case (local, index) =>
      (activeLocal === index.U) -> local.resp.bits
    }
  )

  axi.ar.ready :=
    state === idle && noWritePending && (!eventHit || !snapshotValid || selectedReqReady)
  when(axi.ar.fire) {
    assert(axi.ar.bits.len === 0.U, "PMU AXI reads must be single-beat")
    assert(
      axi.ar.bits.size <= log2Ceil(counterBytes).U,
      s"PMU AXI reads must not exceed $counterBytes bytes"
    )
  }

  axi.r.valid :=
    state === sendReadResponse ||
      (state === waitForRead && selectedRespValid)
  axi.r.bits.id := responseId
  axi.r.bits.data :=
    Mux(state === waitForRead, selectedRespData, responseData)
  axi.r.bits.resp := Mux(responseError, AXI4Parameters.RESP_SLVERR, AXI4Parameters.RESP_OKAY)
  axi.r.bits.last := true.B
  axi.r.bits.user := responseUser
  axi.r.bits.poison := 0.U

  axi.b.valid := state === sendWriteResponse
  axi.b.bits.id := responseId
  axi.b.bits.resp := Mux(responseError, AXI4Parameters.RESP_SLVERR, AXI4Parameters.RESP_OKAY)
  axi.b.bits.user := responseUser

  val writeSlotAddress = writeAddress >> log2Ceil(counterBytes)
  val writeControl =
    writeSlotAddress ===
      ((baseAddress + controlAddress(nCores)) / counterBytes).U &&
      writeStrobe(0) && writeData(0)

  switch(state) {
    is(idle) {
      when(axi.ar.fire) {
        responseId := axi.ar.bits.id
        responseUser := axi.ar.bits.user
        responseError := eventHit && !snapshotValid
        when(eventHit && snapshotValid) {
          activeLocal := OHToUInt(localHits)
          state := waitForRead
        }.otherwise {
          responseData := Mux(
            readControlHit,
            Cat(
              0.U((CounterWidth - 2).W),
              state =/= idle,
              updateRequest
            ),
            0.U
          )
          state := sendReadResponse
        }
      }.elsewhen(startWrite) {
        responseId := writeId
        responseUser := writeUser
        responseError := false.B
        when(writeControl) {
          snapshotValid := false.B
          snapshotTimer := 0.U
          updateRequest := false.B
          state := rearm
        }.otherwise {
          state := sendWriteResponse
        }
      }
    }
    is(waitForRead) {
      when(axi.r.fire) {
        state := idle
      }
    }
    is(rearm) {
      when(allAcksLow && !anyFault) {
        updateRequest := true.B
        state := waitForHigh
      }
    }
    is(waitForHigh) {
      when(allAcksHigh) {
        updateRequest := false.B
        state := waitForLow
      }
    }
    is(waitForLow) {
      when(allAcksLow) {
        settleCycles := 0.U
        state := settleSnapshot
      }
    }
    is(settleSnapshot) {
      // Give the Lock data path and synchronized reset faults three full
      // Uncore cycles after every acknowledgement has returned low.
      settleCycles := settleCycles + 1.U
      when(settleCycles === (SnapshotSettleCycles - 1).U) {
        snapshotValid := true.B
        state := sendWriteResponse
      }
    }
    is(sendReadResponse) {
      when(axi.r.fire) {
        state := idle
      }
    }
    is(sendWriteResponse) {
      when(axi.b.fire) {
        state := idle
      }
    }
  }
  when(state === rearm || state === waitForHigh || state === waitForLow || state === settleSnapshot) {
    snapshotTimer := snapshotTimer + 1.U
    when(snapshotTimer === (snapshotTimeoutCycles - 1).U || (state =/= rearm && anyFault)) {
      updateRequest := false.B
      snapshotValid := false.B
      responseError := true.B
      state := sendWriteResponse
    }
  }
}
