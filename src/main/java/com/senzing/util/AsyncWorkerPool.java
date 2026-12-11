package com.senzing.util;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedList;
import java.util.List;

/**
 * Provides a pool of worker threads to execute asynchronous tasks and provide
 * the results.
 *
 * @param <T> The return type from the asynchronous task.
 */
public class AsyncWorkerPool<T>
{
    /**
     * The list of available {@link AsyncWorker} instances.
     */
    private final List<AsyncWorker<T>> available;

    /**
     * The list of all {@link AsyncWorker} instances whether available or not.
     */
    private List<AsyncWorker<T>> allThreads;

    /**
     * Flag indicating if the pool has been marked closed.
     */
    private boolean closed;

    /**
     * A task to be executed.
     *
     * @param <T> The return type for the task.
     */
    public interface Task<T>
    {
        /**
         * Executes the task and returns the result.
         *
         * @return The result of the task.
         *
         * @throws Exception If a failure occurs.
         */
        T execute()
            throws Exception;
    }

    /**
     * The asynchronous result associated with a previously executed task.
     *
     * @param <T> The type of the result returned.
     */
    public static class AsyncResult<T>
    {
        private T value;
        private Exception failure;

        private AsyncResult(T value, Exception failure)
        {
            this.value = value;
            this.failure = failure;
        }

        /**
         * Returns the value produced by the completed task. If an exception is
         * thrown by the task and it does not complete then this throws the
         * associated failure.
         *
         * @return The value produced by the completed task.
         * @throws Exception If a failure occurs.
         */
        public T getValue()
            throws Exception
        {
            if (this.failure != null) throw this.failure;
            return this.value;
        }

        /**
         * Returns a diagnostic string describing this instance.
         *
         * @return A diagnostic string describing this instance.
         */
        public String toString()
        {
            return "{ value=[ " + this.value
                + " ]" + ((this.failure != null)
                          ? ", failure=[ " + this.failure + " ]" : "")
                + " }";
        }
    }

    /**
     * Constructs with the specified number of threads in the pool.
     * @param size The number of threads to create in the pool.
     */
    public AsyncWorkerPool(int size)
    {
        this("AsyncWorker", size);
    }

    /**
     * Constructs with the specified thread base name and the number of threads
     * to create.
     *
     * @param baseName The base name to use as a prefix when naming the async
     *                 worker threads in the pool.
     *
     * @param size The number of worker threads to create.
     */
    public AsyncWorkerPool(String baseName, int size)
    {
        this.available = new LinkedList<>();
        this.allThreads = new LinkedList<>();
        this.closed = false;

        // if baseName ends with "-" then strip it off since we will add it back
        if (baseName.endsWith("-")) {
            baseName = baseName.substring(0, baseName.length() - 1);
        }

        int identityHashCode = System.identityHashCode(this);
        for (int index = 0; index < size; index++) {
            AsyncWorker<T> aw = new AsyncWorker<>();
            aw.setName(baseName + "-" + identityHashCode + "-" + index);
            this.available.add(aw);
            this.allThreads.add(aw);
            aw.start();
        }
        this.allThreads = Collections.unmodifiableList(this.allThreads);
    }

    /**
     * Checks if one or more tasks are currently executing.
     *
     * @return <code>true</code> if one or more tasks are currently executing,
     *         otherwise <code>false</code>.
     */
    public boolean isBusy()
    {
        synchronized (this.available) {
            if (this.isClosed()) return false;
            return (this.available.size() < this.allThreads.size());
        }
    }

    /**
     * Executes the specified {@link Task} asynchronously and returns the
     * {@link AsyncResult} (if any) produced by a previous execution of the
     * assigned worker.  The returned {@link AsyncResult} is
     * <code>null</code> if the assigned worker's result has already been
     * consumed or has not executed a previous task.
     *
     * @param task The task to execute.
     * @return The {@link AsyncResult} of the previous execution if ready.
     */
    public AsyncResult<T> execute(Task<T> task)
    {
        synchronized (this.available) {
            AsyncWorker<T> worker = null;
            // wait for an available worker
            while (worker == null && !this.isClosed()) {
                if (this.available.size() == 0) {
                    try {
                        this.available.wait(10000L);
                    } catch (InterruptedException ignore) {
                        // do nothing
                    }
                }
                if (this.available.size() > 0) {
                    worker = this.available.remove(0);
                }
            }

            // check if closed
            if (worker == null || this.isClosed()) {
                throw new IllegalStateException(
                    "Pool closed while attempting to execute a task.");
            }

            // execute the task
            return worker.enlist(task);
        }
    }

    /**
     * Returns the size of the worker thread pool.
     *
     * @return The size of the worker thread pool.
     */
    public int size()
    {
        return this.allThreads.size();
    }

    /**
     * Checks if this pool has been closed.  Once closed, the pool can no longer
     * be used to execute any further tasks.
     *
     * @return <code>true</code> if closed, otherwise <code>false</code>
     */
    public boolean isClosed()
    {
        synchronized (this.available) {
            return this.closed;
        }
    }

    /**
     * Closes this pool so no further tasks can be executed against it.
     *
     * <p>This blocks until every task already handed to {@link
     * #execute(Task)} has finished, then joins each worker thread. A task that
     * never returns will therefore block this method indefinitely. That is
     * deliberate: a worker cannot be stopped safely from outside, and
     * abandoning it would leak the thread and discard the result. A task that
     * may not terminate needs its own timeout.
     *
     * @return The {@link List} of non-null {@link AsyncResult} instances
     *         describing the results from the concluding tasks.
     */
    public List<AsyncResult<T>> close()
    {
        // mark this pool as closed and notify
        synchronized (this.available) {
            this.closed = true;
            this.available.notifyAll();
        }

        List<AsyncResult<T>> results = new ArrayList<>(this.allThreads.size());
        // mark all the threads complete
        for (AsyncWorker<T> thread : this.allThreads) {
            AsyncResult<T> result = thread.retire();
            if (result != null) {
                results.add(result);
            }
        }
        return results;
    }

    /**
     * A worker thread for performing asynchronous tasks.
     */
    private class AsyncWorker<T> extends Thread
    {
        /**
         * Flag to indicate if the worker thread is complete.
         */
        private boolean complete;

        /**
         * The task to execute.
         */
        private Task<T> currentTask = null;

        /**
         * Describes the result previous task.
         */
        private AsyncResult<T> previousResult;

        /**
         * Default constructor.
         */
        private AsyncWorker()
        {
            this.previousResult = null;
            this.complete = false;
        }

        /**
         * Resets the thread so it is ready to execute the next task.
         */
        private synchronized AsyncResult<T> reset()
        {
            AsyncResult<T> prevResult = this.previousResult;
            this.currentTask = null;
            this.previousResult = null;
            return prevResult;
        }

        /**
         * Sets the current task for the thread and returns the result from the
         * previous execution.
         */
        private synchronized AsyncResult<T> enlist(Task<T> task)
        {
            AsyncResult<T> prevResult = this.reset();
            this.currentTask = task;
            this.notifyAll();
            return prevResult;
        }

        /**
         * Checks if the thread has been marked complete and should stop
         * processing tasks.
         *
         * @return <code>true</code> if this instance has been marked complete,
         *         otherwise <code>false</code>.
         */
        private synchronized boolean isComplete()
        {
            return this.complete;
        }

        /**
         * If this thread is busy, this waits for it to no longer be busy, then
         * marks this thread as completed, notifies, and joins against the
         * thread. Finally, this method returns the {@link AsyncResult} from the
         * previous task that was executed (if not yet consumed).
         */
        private AsyncResult<T> retire()
        {
            synchronized (this) {
                while (this.isBusy()) {
                    try {
                        this.wait(2000L);
                    } catch (InterruptedException ignore) {
                        // do nothing
                    }
                }
                this.complete = true;
                this.notifyAll();
            }
            try {
                this.join();
            } catch (InterruptedException ignore) {
                // do nothing
            }
            return this.reset();
        }

        /**
         * Checks if this thread is currently busy executing a task.
         *
         * @return <code>true</code> if this thread is currently busy executing
         *         a task, otherwise <code>false</code>.
         */
        private synchronized boolean isBusy()
        {
            return (this.currentTask != null);
        }

        /**
         * Implement the run method to wait for the next task and execute it.
         * This continues until this thread is marked complete.
         */
        @SuppressWarnings({ "unchecked", "rawtypes" })
        public void run()
        {
            AsyncWorkerPool pool = AsyncWorkerPool.this;

            // Loop until retired. The decision to stop is made INSIDE the
            // monitor below, never from a condition assembled outside it.
            // The previous form,
            //
            //   while (isBusy() || (!isComplete() && !pool.isClosed()))
            //
            // read three pieces of state without holding anything, so a task
            // enlisted between two of those reads could be lost: isBusy()
            // returned false, enlist() then set currentTask, close() then set
            // the pool closed, and the stale third read ended the loop. The
            // worker died holding a task nobody would run, and retire() waited
            // on it forever. Reproduced in 34,329 iterations of
            // construct/execute/execute/close.
            //
            // The pool's closed flag is deliberately not consulted here. It is
            // guarded by the pool's `available` monitor, which execute() holds
            // while calling enlist(), so reading it from inside this worker's
            // monitor would invert that lock order. It is also unnecessary:
            // close() retires every worker, so `complete` is always set.
            while (true) {
                // get the next task to perform
                Task<T> task = null;
                synchronized (this) {
                    // loop while not complete and no task
                    while (this.currentTask == null && !this.complete) {
                        try {
                            this.wait(10000L);
                        } catch (InterruptedException ignore) {
                            // do nothing
                        }
                    }
                    // stop only when retired AND nothing is pending, so a task
                    // enlisted concurrently is always run
                    if (this.currentTask == null && this.complete) break;
                    task = this.currentTask;
                }

                // execute the task and record the result
                AsyncResult<T> result = null;
                try {
                    result = new AsyncResult<>(task.execute(), null);
                } catch (Exception e) {
                    // record any failure for the task
                    result = new AsyncResult<>(null, e);
                } finally {
                    // update worker fields to clear the task and store the
                    // result
                    synchronized (this) {
                        this.currentTask = null;
                        this.previousResult = result;
                        // make sure to notify when done
                        this.notifyAll();
                    }
                }

                // return this instance to the pool
                synchronized (pool.available) {
                    if (!pool.isClosed()) {
                        pool.available.add(this);
                        pool.available.notifyAll();
                    }
                }
            }
        }
    }
}
