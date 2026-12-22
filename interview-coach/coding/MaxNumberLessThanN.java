import java.util.*;

public class MaxNumberLessThanN {
    public String findMaxNumberLessThanN(String n, int[] digits) {
        int t = Integer.parseInt(n);
        Arrays.sort(digits);
        Set<Integer> set = new HashSet<>();
        for(int digit : digits) {
            set.add(digit);
        }
        List<Integer> list = new ArrayList<>();
        while(t > 0) {
            list.add(t % 10);
            t = t / 10;
        }
        int size = list.size();
        int[] res = new int[size];
        Arrays.fill(res, -1);
        for(int i = size - 1; i >= 0; i--) {
            int cur = list.get(i);
            if(i > 0 && set.contains(list.get(i))) {
                res[i] = cur;
                continue;
            }
            int lower = findLower(cur, digits);
            if(lower != -1) {
                res[i] = lower;
                break;
            }
            boolean found = false;
            for(int j = i + 1; j <= size - 1; j++) {
                res[j] = -1; //在找到之前默认-1
                lower = findLower(list.get(j), digits);
                if(lower != -1) {
                    found = true;
                    res[j] = lower;
                    break;
                }
            }
            if(!found) size --;
            break;
        }
        //收集结果
        StringBuilder sb = new StringBuilder();
        for(int i = size - 1; i >= 0; i--) {
            int val = res[i] == -1? digits[digits.length - 1] : res[i];
            if(val == 0 && i == size - 1) continue;
            sb.append(val);
        }
        return sb.length() == 0 ? "-1" : sb.toString();
    }
    private int findLower(int cur, int[] digits) {
        for(int i = digits.length - 1; i >=0; i--) {
            if(cur > digits[i]) return digits[i];
        }
        return -1;
    }

    public static void main(String[] args) {
        MaxNumberLessThanN instance = new MaxNumberLessThanN();
        String res = instance.findMaxNumberLessThanN("1000", new int[]{0, 1, 9});
        System.out.println(res);
        String res1 = instance.findMaxNumberLessThanN("23121", new int[]{2,4,9});
        System.out.println(res1);
        String res2 = instance.findMaxNumberLessThanN("2533", new int[]{1, 2,4,9});
        System.out.println(res2);
    }
}