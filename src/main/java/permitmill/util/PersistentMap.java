package permitmill.util;

import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.Predicate;

/**
 * Immutable ordered map with structural sharing. Holding another reference is constant time and an
 * update copies only the path to the changed key, so a transactional snapshot never copies settled
 * entries. Keys iterate in ascending natural order.
 */
public final class PersistentMap<K extends Comparable<? super K>, V> {
    private static final PersistentMap<?, ?> EMPTY = new PersistentMap<>(null);

    private final Node<K, V> root;

    private PersistentMap(Node<K, V> root) {
        this.root = root;
    }

    @SuppressWarnings("unchecked")
    public static <K extends Comparable<? super K>, V> PersistentMap<K, V> empty() {
        return (PersistentMap<K, V>) EMPTY;
    }

    public int size() {
        return size(root);
    }

    public boolean isEmpty() {
        return root == null;
    }

    public V get(K key) {
        Objects.requireNonNull(key);
        Node<K, V> node = root;
        while (node != null) {
            int order = key.compareTo(node.key);
            if (order == 0) {
                return node.value;
            }
            node = order < 0 ? node.left : node.right;
        }
        return null;
    }

    public java.util.Collection<V> values() {
        var result = new java.util.ArrayList<V>(size());
        forEach((key, value) -> result.add(value));
        return java.util.List.copyOf(result);
    }

    public PersistentMap<K, V> put(K key, V value) {
        Objects.requireNonNull(key);
        Objects.requireNonNull(value);
        return new PersistentMap<>(insert(root, key, value));
    }

    public PersistentMap<K, V> remove(K key) {
        Objects.requireNonNull(key);
        Node<K, V> next = delete(root, key);
        return next == root ? this : new PersistentMap<>(next);
    }

    public void forEach(BiConsumer<? super K, ? super V> action) {
        walk(root, action);
    }

    /**
     * Visits ascending keys while {@code condition} holds and stops at the first key that fails it.
     * The caller pays for the visited prefix, not for the whole map.
     */
    public void forEachWhile(Predicate<? super K> condition, BiConsumer<? super K, ? super V> action) {
        walkWhile(root, condition, action);
    }

    private static <K, V> void walk(Node<K, V> node, BiConsumer<? super K, ? super V> action) {
        if (node == null) {
            return;
        }
        walk(node.left, action);
        action.accept(node.key, node.value);
        walk(node.right, action);
    }

    private static <K, V> boolean walkWhile(Node<K, V> node, Predicate<? super K> condition,
                                            BiConsumer<? super K, ? super V> action) {
        if (node == null) {
            return true;
        }
        if (!walkWhile(node.left, condition, action)) {
            return false;
        }
        if (!condition.test(node.key)) {
            return false;
        }
        action.accept(node.key, node.value);
        return walkWhile(node.right, condition, action);
    }

    private static <K extends Comparable<? super K>, V> Node<K, V> insert(Node<K, V> node, K key, V value) {
        if (node == null) {
            return new Node<>(key, value, null, null);
        }
        int order = key.compareTo(node.key);
        if (order == 0) {
            return new Node<>(key, value, node.left, node.right);
        }
        if (order < 0) {
            return balance(new Node<>(node.key, node.value, insert(node.left, key, value), node.right));
        }
        return balance(new Node<>(node.key, node.value, node.left, insert(node.right, key, value)));
    }

    private static <K extends Comparable<? super K>, V> Node<K, V> delete(Node<K, V> node, K key) {
        if (node == null) {
            return null;
        }
        int order = key.compareTo(node.key);
        if (order < 0) {
            Node<K, V> left = delete(node.left, key);
            return left == node.left ? node : balance(new Node<>(node.key, node.value, left, node.right));
        }
        if (order > 0) {
            Node<K, V> right = delete(node.right, key);
            return right == node.right ? node : balance(new Node<>(node.key, node.value, node.left, right));
        }
        if (node.left == null) {
            return node.right;
        }
        if (node.right == null) {
            return node.left;
        }
        Node<K, V> first = first(node.right);
        return balance(new Node<>(first.key, first.value, node.left, deleteFirst(node.right)));
    }

    private static <K, V> Node<K, V> first(Node<K, V> node) {
        Node<K, V> current = node;
        while (current.left != null) {
            current = current.left;
        }
        return current;
    }

    private static <K, V> Node<K, V> deleteFirst(Node<K, V> node) {
        if (node.left == null) {
            return node.right;
        }
        return balance(new Node<>(node.key, node.value, deleteFirst(node.left), node.right));
    }

    private static <K, V> Node<K, V> balance(Node<K, V> node) {
        int skew = height(node.left) - height(node.right);
        if (skew > 1) {
            Node<K, V> left = node.left;
            if (height(left.left) < height(left.right)) {
                left = rotateLeft(left);
            }
            return rotateRight(new Node<>(node.key, node.value, left, node.right));
        }
        if (skew < -1) {
            Node<K, V> right = node.right;
            if (height(right.right) < height(right.left)) {
                right = rotateRight(right);
            }
            return rotateLeft(new Node<>(node.key, node.value, node.left, right));
        }
        return node;
    }

    private static <K, V> Node<K, V> rotateRight(Node<K, V> node) {
        Node<K, V> left = node.left;
        return new Node<>(left.key, left.value, left.left,
            new Node<>(node.key, node.value, left.right, node.right));
    }

    private static <K, V> Node<K, V> rotateLeft(Node<K, V> node) {
        Node<K, V> right = node.right;
        return new Node<>(right.key, right.value,
            new Node<>(node.key, node.value, node.left, right.left), right.right);
    }

    private static <K, V> int height(Node<K, V> node) {
        return node == null ? 0 : node.height;
    }

    private static <K, V> int size(Node<K, V> node) {
        return node == null ? 0 : node.size;
    }

    private static final class Node<K, V> {
        private final K key;
        private final V value;
        private final Node<K, V> left;
        private final Node<K, V> right;
        private final int height;
        private final int size;

        private Node(K key, V value, Node<K, V> left, Node<K, V> right) {
            this.key = key;
            this.value = value;
            this.left = left;
            this.right = right;
            height = 1 + Math.max(height(left), height(right));
            size = 1 + size(left) + size(right);
        }
    }
}
