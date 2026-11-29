;; Cross-instance indirect tail-call peer A: shares a funcref table and tag with peer B.
(module
  (type $tag_i (func (param i32)))
  (type $ii_i (func (param i32 i32) (result i32)))
  (type $ir_r (func (param i32 externref) (result externref)))
  (type $r_i (func (param externref) (result i32)))
  (type $i_i (func (param i32) (result i32)))
  (type $v_i (func (result i32)))
  (type $v_v (func))

  (import "env" "table" (table $t 8 funcref))
  (import "env" "err" (tag $err (type $tag_i)))
  (import "env" "started" (func $started))

  (elem (i32.const 0) $ping)
  (elem (i32.const 2) $ping_ref)
  (elem (i32.const 6) $loop_a)

  (func $ping (export "ping") (type $ii_i) (param $n i32) (param $acc i32) (result i32)
    (if (i32.eqz (local.get $n))
      (then (return (local.get $acc))))
    (return_call_indirect $t (type $ii_i)
      (i32.sub (local.get $n) (i32.const 1))
      (i32.add (local.get $acc) (i32.const 1))
      (i32.const 1)))

  ;; Non-tail caller with live values on the stack around a re-entrant cross-instance bounce.
  (func (export "nested") (param $n i32) (result i32)
    (i32.add
      (i32.const 100)
      (call $ping (local.get $n) (i32.const 0))))

  ;; Pushes dead values below the tail-call arguments to verify stack unwinding on cross-instance tail call.
  (func $mid_with_garbage (param $n i32) (result i32)
    (i32.const 777)
    (i32.const 888)
    (return_call_indirect $t (type $ii_i)
      (local.get $n)
      (i32.const 0)
      (i32.const 1))
    (drop)
    (drop))

  (func (export "nested_with_garbage") (param $n i32) (result i32)
    (i32.add
      (i32.const 100)
      (call $mid_with_garbage (local.get $n))))

  (func $ping_ref (export "ping_ref") (type $ir_r) (param $n i32) (param $r externref) (result externref)
    (if (i32.eqz (local.get $n))
      (then (return (local.get $r))))
    (return_call_indirect $t (type $ir_r)
      (i32.sub (local.get $n) (i32.const 1))
      (local.get $r)
      (i32.const 3)))

  (func (export "tail_ref_to_i32") (type $r_i) (param $r externref) (result i32)
    (return_call_indirect $t (type $r_i)
      (local.get $r)
      (i32.const 4)))

  ;; Calls slot 1 ((i32, i32) -> i32) with mismatched expected type () -> i32.
  (func (export "tail_type_mismatch") (type $v_i) (result i32)
    (return_call_indirect $t (type $v_i) (i32.const 1)))

  ;; return_call_indirect exits this frame before invoking B's throw_err, so this try_table must not catch it.
  (func $tail_throw (export "tail_throw") (result i32)
    (block $caught (result i32)
      (try_table (catch $err $caught)
        (return_call_indirect $t (type $i_i) (i32.const 42) (i32.const 5)))
      (return (i32.const -1)))
    (i32.add (i32.const 1000)))

  ;; Caller's try_table must catch the exception thrown after $tail_throw tail-called into B.
  (func (export "caller_catches_tail_throw") (result i32)
    (block $caught (result i32)
      (try_table (catch $err $caught)
        (return (call $tail_throw)))
      (return (i32.const -1))))

  (func $loop_a (type $v_v)
    (return_call_indirect $t (type $v_v) (i32.const 7)))

  (func (export "cycle") (type $v_v)
    (call $started)
    (return_call_indirect $t (type $v_v) (i32.const 7))))
